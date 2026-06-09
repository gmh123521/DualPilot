package cn.mahir.dual.pilot.chat.service;

import cn.mahir.dual.pilot.ai.model.SubTaskPlan;
import cn.mahir.dual.pilot.ai.service.KnowEngineChatAiService;
import cn.mahir.dual.pilot.ai.service.PlannerAgent;
import cn.mahir.dual.pilot.ai.service.PromptService;
import cn.mahir.dual.pilot.chat.entity.ChatParam;
import cn.mahir.dual.pilot.chat.memory.DatabaseChatMemoryStore;
import cn.mahir.dual.pilot.document.entity.TableMeta;
import cn.mahir.dual.pilot.document.service.KnowEngineTableMetaService;
import cn.mahir.dual.pilot.document.service.KnowledgeSegmentService;
import cn.mahir.dual.pilot.rag.modules.KnowEngineElasticsearchContentRetriever;
import cn.mahir.dual.pilot.rag.modules.KnowEngineSqlDatabaseContentRetriever;
import dev.langchain4j.community.rag.content.retriever.neo4j.Neo4jGraph;
import dev.langchain4j.community.rag.content.retriever.neo4j.Neo4jText2CypherRetriever;
import dev.langchain4j.experimental.rag.content.retriever.sql.SqlDatabaseContentRetriever;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.store.embedding.elasticsearch.ElasticsearchConfigurationKnn;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.client.RestClient;
import org.neo4j.driver.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static cn.mahir.dual.pilot.rag.config.ElasticSearchConfiguration.INDEX_NAME;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 复杂问题规划-执行 Agent 编排器。
 * <p>
 * 触发链路：
 * <ol>
 *   <li>{@link PlannerAgent} 将原始查询拆解为带依赖的子任务 DAG</li>
 *   <li>按拓扑顺序划分 wave，每个 wave 内的子任务通过虚拟线程并行执行</li>
 *   <li>每个子任务根据 {@code dataSource} 路由到对应检索器（ES / Text2SQL / Text2Cypher）</li>
 *   <li>所有子任务完成后将检索上下文注入合成 LLM，流式输出最终答案</li>
 * </ol>
 *
 * @author Mahir
 */
@Service
@Slf4j
public class PlannerExecutorService {

    @Autowired
    private ChatModel chatModel;

    @Autowired
    private StreamingChatModel streamingChatModel;

    @Autowired
    private OpenAiEmbeddingModel openAiEmbeddingModel;

    @Autowired
    private RestClient restClient;

    @Autowired
    private Driver neo4jDriver;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private KnowledgeSegmentService knowledgeSegmentService;

    @Autowired
    private KnowEngineTableMetaService knowEngineTableMetaService;

    @Autowired
    private PromptService promptService;

    @Autowired
    private DatabaseChatMemoryStore databaseChatMemoryStore;

    @Value("classpath:prompts/text-to-sql-prompt.txt")
    private Resource textToSqlPrompt;

    @Value("classpath:sql/retrieve_tables.sql")
    private Resource tablesSql;

    public Flux<String> execute(ChatParam chatParam) {
        return Flux.<String>create(sink -> {
            Consumer<String> progress = sink::next;

            try {
                progress.accept("[PROGRESS]:正在规划任务...");

                // 1. 调用 Planner 拆分子任务
                PlannerAgent planner = AiServices.builder(PlannerAgent.class)
                        .chatModel(chatModel)
                        .build();
                SubTaskPlan plan = planner.plan(chatParam.content());

                if (plan == null || CollectionUtils.isEmpty(plan.subTasks())) {
                    sink.error(new IllegalStateException("Planner 返回空规划"));
                    return;
                }
                log.info("Planner 规划完成，subTasks={}", plan.subTasks().size());
                progress.accept("[PROGRESS]:已生成 " + plan.subTasks().size() + " 个子任务，开始并行执行");

                // 把详细的子任务信息（id + query + dataSource）一次性推给前端，便于卡片展示真实任务摘要
                progress.accept("[AGENT_PLAN]:" + buildAgentPlanJson(plan));

                // 2. 拓扑排序，按 wave 并行执行
                Map<String, String> taskResults = new ConcurrentHashMap<>();
                executeDag(plan.subTasks(), taskResults, progress);

                // 3. 合成最终答案
                progress.accept("[PROGRESS]:正在合成最终答案...");
                String synthesisSystemPrompt = buildSynthesisSystemPrompt(chatParam, plan, taskResults);

                KnowEngineChatAiService synthesisService = AiServices.builder(KnowEngineChatAiService.class)
                        .streamingChatModel(streamingChatModel)
                        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.builder()
                                .id(memoryId)
                                .maxMessages(10)
                                .chatMemoryStore(databaseChatMemoryStore)
                                .build())
                        .systemMessage(synthesisSystemPrompt)
                        .build();

                StringBuilder contentBuilder = new StringBuilder();
                synthesisService.streamChat(chatParam.conversationId(), chatParam.content())
                        .doOnNext(contentBuilder::append)
                        .subscribe(sink::next,
                                sink::error,
                                () -> sink.complete());

            } catch (Exception e) {
                log.error("PlannerExecutor 执行异常", e);
                sink.error(e);
            }
        }).subscribeOn(Schedulers.boundedElastic())
                .publishOn(Schedulers.parallel());
    }

    /**
     * Kahn 拓扑排序 + 虚拟线程逐层并行执行。
     * <p>
     * 每个 wave 内的子任务依赖已就绪，使用虚拟线程并行调度；
     * 上一 wave 全部完成后再调度下一 wave。
     */
    private void executeDag(List<SubTaskPlan.SubTask> subTasks,
                            Map<String, String> taskResults,
                            Consumer<String> progress) {
        List<List<SubTaskPlan.SubTask>> waves = computeWaves(subTasks);
        Set<String> completed = ConcurrentHashMap.newKeySet();
        AtomicInteger doneCount = new AtomicInteger(0);
        int totalCount = subTasks.size();

        for (List<SubTaskPlan.SubTask> wave : waves) {
            CountDownLatch latch = new CountDownLatch(wave.size());
            for (SubTaskPlan.SubTask task : wave) {
                Thread.ofVirtual().name("planner-task-" + task.id()).start(() -> {
                    try {
                        String result = executeSubTask(task, taskResults);
                        taskResults.put(task.id(), result);
                    } catch (Exception ex) {
                        log.warn("子任务 {} 执行失败，记录空结果继续", task.id(), ex);
                        taskResults.put(task.id(), "（该子任务执行失败：" + ex.getMessage() + "）");
                    } finally {
                        completed.add(task.id());
                        progress.accept("[PROGRESS]:子任务 " + task.id() + " 完成 ("
                                + doneCount.incrementAndGet() + "/" + totalCount + ")");
                        latch.countDown();
                    }
                });
            }
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("DAG 执行被中断", e);
            }
        }
    }

    /**
     * Kahn 拓扑排序：把子任务划分成多轮 wave，每轮 wave 内的任务依赖均已就绪。
     * <p>
     * 抽离为静态方法以便独立单测，无副作用、无外部依赖。
     *
     * @throws IllegalStateException 若 DAG 存在环或依赖了不存在的任务 id
     */
    static List<List<SubTaskPlan.SubTask>> computeWaves(List<SubTaskPlan.SubTask> subTasks) {
        Map<String, SubTaskPlan.SubTask> idToTask = subTasks.stream()
                .collect(Collectors.toMap(SubTaskPlan.SubTask::id, t -> t));
        Map<String, Integer> inDegree = new HashMap<>();
        for (SubTaskPlan.SubTask t : subTasks) {
            int deg = t.dependsOn() == null ? 0 : t.dependsOn().size();
            inDegree.put(t.id(), deg);
        }

        List<List<SubTaskPlan.SubTask>> waves = new ArrayList<>();
        Set<String> completed = new HashSet<>();
        int totalCount = subTasks.size();

        while (completed.size() < totalCount) {
            List<SubTaskPlan.SubTask> wave = inDegree.entrySet().stream()
                    .filter(e -> e.getValue() == 0 && !completed.contains(e.getKey()))
                    .map(e -> idToTask.get(e.getKey()))
                    .collect(Collectors.toList());

            if (wave.isEmpty()) {
                throw new IllegalStateException("DAG 检测到环或无法到达的任务，剩余任务: "
                        + idToTask.keySet().stream().filter(id -> !completed.contains(id)).toList());
            }

            waves.add(wave);
            for (SubTaskPlan.SubTask task : wave) {
                completed.add(task.id());
                for (SubTaskPlan.SubTask other : subTasks) {
                    if (other.dependsOn() != null && other.dependsOn().contains(task.id())) {
                        inDegree.merge(other.id(), -1, Integer::sum);
                    }
                }
            }
        }
        return waves;
    }

    /**
     * 单个子任务的执行逻辑：
     * 根据 dataSource 路由到对应检索器，将检索结果拼接为字符串返回。
     * 若存在 dependsOn 则把前置结果作为上下文拼到 query 前面。
     */
    private String executeSubTask(SubTaskPlan.SubTask task, Map<String, String> previous) {
        String query = task.query();
        if (task.dependsOn() != null && !task.dependsOn().isEmpty()) {
            StringBuilder ctx = new StringBuilder("【前置任务结果】\n");
            for (String depId : task.dependsOn()) {
                String r = previous.getOrDefault(depId, "");
                ctx.append("[").append(depId).append("] ").append(r).append("\n");
            }
            ctx.append("\n【当前子任务】\n").append(task.query());
            query = ctx.toString();
        }

        ContentRetriever retriever = buildRetriever(task.dataSource());
        if (retriever == null) {
            return "（未识别的数据源 " + task.dataSource() + "，已跳过）";
        }

        List<Content> contents = retriever.retrieve(new Query(query));
        if (CollectionUtils.isEmpty(contents)) {
            return "（无检索结果）";
        }

        return contents.stream()
                .map(c -> c.textSegment().text())
                .collect(Collectors.joining("\n---\n"));
    }

    private ContentRetriever buildRetriever(String dataSource) {
        if (dataSource == null) {
            return null;
        }
        return switch (dataSource.toUpperCase(Locale.ROOT)) {
            case "KNOWLEDGE_BASE" -> KnowEngineElasticsearchContentRetriever.builder()
                    .configuration(ElasticsearchConfigurationKnn.builder().build())
                    .maxResults(5)
                    .minScore(0.5)
                    .embeddingModel(openAiEmbeddingModel)
                    .restClient(restClient)
                    .indexName(INDEX_NAME)
                    .knowledgeSegmentService(knowledgeSegmentService)
                    .build();
            case "RELATIONAL_DB" -> {
                try {
                    ContentRetriever fallback = KnowEngineElasticsearchContentRetriever.builder()
                            .configuration(ElasticsearchConfigurationKnn.builder().build())
                            .maxResults(5)
                            .minScore(0.5)
                            .embeddingModel(openAiEmbeddingModel)
                            .restClient(restClient)
                            .indexName(INDEX_NAME)
                            .knowledgeSegmentService(knowledgeSegmentService)
                            .build();
                    SqlDatabaseContentRetriever sql = SqlDatabaseContentRetriever.builder()
                            .dataSource(dataSource())
                            .promptTemplate(new PromptTemplate(textToSqlPrompt.getContentAsString(UTF_8)))
                            .databaseStructure(buildDatabaseStructure())
                            .chatModel(chatModel)
                            .build();
                    yield new KnowEngineSqlDatabaseContentRetriever(sql, fallback);
                } catch (IOException e) {
                    log.warn("构建 SQL retriever 失败", e);
                    yield null;
                }
            }
            case "GRAPH_DB" -> Neo4jText2CypherRetriever.builder()
                    .graph(Neo4jGraph.builder().driver(neo4jDriver).build())
                    .chatModel(chatModel)
                    .build();
            default -> null;
        };
    }

    /**
     * 注：这里同名是为了在 switch lambda 内访问字段而不与局部变量冲突。
     */
    private DataSource dataSource() {
        return this.dataSource;
    }

    /**
     * 仅向前端暴露粗粒度元信息：每个子任务的 id + 数据源类别 + 动作类别（人类可读标签）。
     * <p>
     * 不输出 LLM 生成的原文 query，避免：
     * 1) 暴露包含订单号 / 车牌等敏感信息的子任务原文；
     * 2) 暴露 Planner Prompt 调试细节；
     * 3) 让前端误把子查询当作可信展示文案。
     */
    private String buildAgentPlanJson(SubTaskPlan plan) {
        // 同类 dataSource 出现多次时（如对比 A 和 B 的两次 RELATIONAL_DB 查询），
        // 在 label 后追加 #N 序号便于用户区分；单次出现则保持纯标签
        Map<String, Integer> typeCounter = new HashMap<>();
        for (SubTaskPlan.SubTask t : plan.subTasks()) {
            typeCounter.merge(t.dataSource(), 1, Integer::sum);
        }
        Map<String, Integer> typeIndex = new HashMap<>();

        List<Map<String, String>> tasks = plan.subTasks().stream().map(t -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("dataSource", t.dataSource());
            String baseLabel = labelOf(t.dataSource());
            if (typeCounter.getOrDefault(t.dataSource(), 0) > 1) {
                int idx = typeIndex.merge(t.dataSource(), 1, Integer::sum);
                m.put("label", baseLabel + " #" + idx);
            } else {
                m.put("label", baseLabel);
            }
            return m;
        }).toList();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(tasks);
        } catch (Exception e) {
            log.warn("序列化 AgentPlan 失败", e);
            return "[]";
        }
    }

    /** 数据源 → 人类可读标签（前端卡片展示用） */
    private static String labelOf(String dataSource) {
        if (dataSource == null) return "执行子任务";
        return switch (dataSource.toUpperCase(Locale.ROOT)) {
            case "KNOWLEDGE_BASE" -> "检索知识库";
            case "RELATIONAL_DB"  -> "查询业务数据";
            case "GRAPH_DB"       -> "图谱关系查询";
            default -> "执行子任务";
        };
    }

    private String buildDatabaseStructure() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(tablesSql.getContentAsString(UTF_8));
        List<TableMeta> tableMetas = knowEngineTableMetaService.list();
        if (!CollectionUtils.isEmpty(tableMetas)) {
            sb.append("\n\n");
            String dynamicSql = tableMetas.stream()
                    .filter(meta -> meta.getCreateSql() != null && !meta.getCreateSql().isBlank())
                    .map(TableMeta::getCreateSql)
                    .collect(Collectors.joining("\n\n"));
            sb.append(dynamicSql);
        }
        return sb.toString();
    }

    /**
     * 构建合成阶段的 System Prompt：
     * 把意图域 Prompt + 子任务编号、查询、结果 一并注入，让合成 LLM 基于多源结果总结。
     */
    private String buildSynthesisSystemPrompt(ChatParam chatParam,
                                              SubTaskPlan plan,
                                              Map<String, String> taskResults) {
        String intentPrompt = promptService.getPrompt(chatParam.intentRecognitionResult());
        StringBuilder sb = new StringBuilder();
        sb.append(intentPrompt).append("\n\n");
        sb.append("# 多智能体子任务检索结果\n");
        sb.append("用户的原始问题被规划 Agent 拆为以下子任务并已完成检索，请基于这些结果作答，禁止编造未出现的信息。\n\n");
        sb.append("规划理由：").append(plan.reasoning() == null ? "" : plan.reasoning()).append("\n\n");
        for (SubTaskPlan.SubTask task : plan.subTasks()) {
            sb.append("## [").append(task.id()).append("] ").append(task.dataSource()).append("\n");
            sb.append("子查询：").append(task.query()).append("\n");
            sb.append("结果：\n").append(taskResults.getOrDefault(task.id(), "（无结果）")).append("\n\n");
        }
        sb.append("# 输出要求\n");
        sb.append("1. 综合以上多个子任务结果回答用户原始问题，注重对比、归纳与条件依赖关系。\n");
        sb.append("2. 若部分子任务无结果，需在回答中如实说明，不要捏造。\n");
        sb.append("3. 保持回答连贯自然，不要直接出现 t1/t2 等子任务编号。\n");
        return sb.toString();
    }
}
