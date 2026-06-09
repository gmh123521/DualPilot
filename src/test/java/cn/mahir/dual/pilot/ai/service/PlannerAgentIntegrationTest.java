package cn.mahir.dual.pilot.ai.service;

import cn.mahir.dual.pilot.ai.model.SubTaskPlan;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PlannerAgent 真实 LLM 集成测试。
 * <p>
 * 验证规划 Prompt 在常见复杂场景下能否产出**结构正确**的子任务 DAG（不强校验自然语言措辞）。
 * <p>
 * <b>运行方式：</b>需手动放开 {@link Disabled}，并通过系统属性传入 {@code -Ddashscope.api.key=sk-xxx}。
 * 默认禁用以避免 CI 烧钱。
 *
 * @author Mahir
 */
@Disabled("集成测试：需要手动运行，会真实调用 LLM API 产生费用。运行示例: mvn -Dtest=PlannerAgentIntegrationTest -Ddashscope.api.key=sk-xxx test")
class PlannerAgentIntegrationTest {

    private static final String MODEL_NAME = "qwen3.7-max";
    private static final String BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    private PlannerAgent buildAgent() {
        String apiKey = System.getProperty("dashscope.api.key");
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = System.getenv("DASHSCOPE_API_KEY");
        }
        assertNotNull(apiKey, "需通过 -Ddashscope.api.key 或 环境变量 DASHSCOPE_API_KEY 提供 key");

        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .apiKey(apiKey)
                .modelName(MODEL_NAME)
                .baseUrl(BASE_URL)
                .temperature(0.1)
                .build();

        return AiServices.builder(PlannerAgent.class)
                .chatModel(chatModel)
                .build();
    }

    /** 多车型对比 + 多维度 + 多源 — Prompt few-shot 中的典型 4 独立任务案例 */
    @Test
    @DisplayName("多车型对比应拆为多个独立子任务")
    void multiCarComparison_shouldDecomposeIntoIndependentSubtasks() {
        PlannerAgent agent = buildAgent();
        String query = "帮我对比一下 A6L 和 Model 3 的续航和保养费用，再看看这两款最近有没有召回。";

        SubTaskPlan plan = agent.plan(query);

        printPlan(query, plan);
        assertNotNull(plan);
        assertNotNull(plan.subTasks());
        assertTrue(plan.subTasks().size() >= 2,
                "对比类问题至少应拆出 2 个子任务，实际: " + plan.subTasks().size());

        // 每个子任务都应有非空 query 和合法 dataSource
        for (SubTaskPlan.SubTask t : plan.subTasks()) {
            assertNotNull(t.id(), "子任务 id 不能为 null");
            assertNotNull(t.query(), "子任务 query 不能为 null");
            assertFalse(t.query().isBlank(), "子任务 query 不能为空白");
            assertTrue(Set.of("KNOWLEDGE_BASE", "RELATIONAL_DB", "GRAPH_DB").contains(t.dataSource()),
                    "dataSource 必须是三种枚举之一，实际: " + t.dataSource());
        }

        // 所有 id 应唯一
        Set<String> ids = plan.subTasks().stream()
                .map(SubTaskPlan.SubTask::id).collect(Collectors.toSet());
        assertEquals(plan.subTasks().size(), ids.size(), "子任务 id 必须唯一");
    }

    /** 条件依赖：先查 A 再查 B — Prompt few-shot 中召回 -> 维修攻略案例 */
    @Test
    @DisplayName("条件依赖问题应产出带 dependsOn 的链式 DAG")
    void conditionalDependency_shouldEmitDependsOn() {
        PlannerAgent agent = buildAgent();
        String query = "我那辆车最近有没有召回？相同的问题有没有维修攻略？";

        SubTaskPlan plan = agent.plan(query);

        printPlan(query, plan);
        assertNotNull(plan);
        assertTrue(plan.subTasks().size() >= 2);

        boolean hasDep = plan.subTasks().stream()
                .anyMatch(t -> t.dependsOn() != null && !t.dependsOn().isEmpty());
        assertTrue(hasDep, "条件依赖问题至少应有一个子任务声明 dependsOn");

        // 所有 dependsOn 引用必须指向真实存在的 id（不能引用不存在）
        Set<String> ids = plan.subTasks().stream()
                .map(SubTaskPlan.SubTask::id).collect(Collectors.toSet());
        for (SubTaskPlan.SubTask t : plan.subTasks()) {
            if (t.dependsOn() == null) continue;
            for (String dep : t.dependsOn()) {
                assertTrue(ids.contains(dep),
                        "子任务 " + t.id() + " 引用了不存在的依赖 id: " + dep);
            }
        }

        // 不能存在自环
        for (SubTaskPlan.SubTask t : plan.subTasks()) {
            if (t.dependsOn() == null) continue;
            assertFalse(t.dependsOn().contains(t.id()),
                    "子任务 " + t.id() + " 不能依赖自己");
        }
    }

    /** 图关系两跳查询 */
    @Test
    @DisplayName("两跳图关系问题应路由到 GRAPH_DB")
    void graphTwoHop_shouldPreferGraphDb() {
        PlannerAgent agent = buildAgent();
        String query = "Model 3 的电池由谁供应，这家供应商还供应了哪些品牌？";

        SubTaskPlan plan = agent.plan(query);

        printPlan(query, plan);
        assertNotNull(plan);

        boolean hasGraph = plan.subTasks().stream()
                .anyMatch(t -> "GRAPH_DB".equals(t.dataSource()));
        assertTrue(hasGraph, "两跳关系问题应至少有一个子任务路由到 GRAPH_DB");
    }

    private static void printPlan(String query, SubTaskPlan plan) {
        System.out.println("\n========== Planner 输出 ==========");
        System.out.println("Query: " + query);
        System.out.println("Reasoning: " + (plan == null ? "null" : plan.reasoning()));
        if (plan == null || plan.subTasks() == null) {
            System.out.println("subTasks: null");
            return;
        }
        for (SubTaskPlan.SubTask t : plan.subTasks()) {
            System.out.printf("  [%s] dataSource=%-15s dependsOn=%s%n    query=%s%n",
                    t.id(),
                    t.dataSource(),
                    t.dependsOn() == null ? "[]" : t.dependsOn(),
                    t.query());
        }
        System.out.println("=================================\n");
    }
}
