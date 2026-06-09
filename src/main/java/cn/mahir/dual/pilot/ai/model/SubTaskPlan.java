package cn.mahir.dual.pilot.ai.model;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

/**
 * Planner 输出的子任务规划结果。
 * <p>
 * 由 LLM 将复杂问题拆解为带依赖的子任务 DAG，
 * 调度层按 {@link SubTask#dependsOn()} 拓扑排序后并行执行。
 *
 * @author Mahir
 */
public record SubTaskPlan(

        @JsonPropertyDescription("规划推理过程，简要说明为什么这样拆分")
        String reasoning,

        @JsonPropertyDescription("子任务列表，按 DAG 依赖关系组织；无依赖的子任务可并行执行")
        List<SubTask> subTasks) {

    /**
     * 单个子任务定义。
     */
    public record SubTask(

            @JsonPropertyDescription("子任务唯一标识，例如 t1、t2，供 dependsOn 引用")
            String id,

            @JsonPropertyDescription("子任务自然语言查询，将作为 Query 传给对应检索器，需要语义自包含")
            String query,

            @JsonPropertyDescription("数据源策略，仅可选：KNOWLEDGE_BASE-向量/全文检索；RELATIONAL_DB-Text2SQL；GRAPH_DB-Text2Cypher")
            String dataSource,

            @JsonPropertyDescription("依赖的前置子任务 id 列表，无依赖填空数组；存在依赖时本任务会在前置任务全部完成后再执行")
            List<String> dependsOn) {
    }
}
