package cn.mahir.dual.pilot.chat.service;

import cn.mahir.dual.pilot.ai.model.SubTaskPlan;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PlannerExecutorService#computeWaves(List)} 拓扑排序逻辑单元测试。
 * <p>
 * 不依赖 Spring 容器、LLM、检索器，纯函数测试。
 * 覆盖 5 种典型 DAG 形状 + 异常分支。
 *
 * @author Mahir
 */
class PlannerExecutorServiceTopologyTest {

    /** 全独立任务：所有任务应在同一 wave 并行 */
    @Test
    void allIndependent_singleWave() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("t1"),
                task("t2"),
                task("t3"),
                task("t4")
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(1, waves.size(), "全独立任务应一轮搞定");
        assertEquals(Set.of("t1", "t2", "t3", "t4"), idsOf(waves.get(0)));
    }

    /** 完全链式：t1 -> t2 -> t3，每个 wave 一个任务 */
    @Test
    void fullyChained_oneTaskPerWave() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("t1"),
                task("t2", "t1"),
                task("t3", "t2")
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(3, waves.size());
        assertEquals(Set.of("t1"), idsOf(waves.get(0)));
        assertEquals(Set.of("t2"), idsOf(waves.get(1)));
        assertEquals(Set.of("t3"), idsOf(waves.get(2)));
    }

    /** 菱形依赖：t1 -> (t2, t3) -> t4 */
    @Test
    void diamond_threeWaves() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("t1"),
                task("t2", "t1"),
                task("t3", "t1"),
                task("t4", "t2", "t3")
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(3, waves.size());
        assertEquals(Set.of("t1"), idsOf(waves.get(0)));
        assertEquals(Set.of("t2", "t3"), idsOf(waves.get(1)), "t2 t3 应在同一 wave 并行");
        assertEquals(Set.of("t4"), idsOf(waves.get(2)));
    }

    /** 混合：两条独立链同时存在 */
    @Test
    void mixedIndependentChains() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("a1"),
                task("a2", "a1"),
                task("b1"),
                task("b2", "b1")
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(2, waves.size());
        assertEquals(Set.of("a1", "b1"), idsOf(waves.get(0)));
        assertEquals(Set.of("a2", "b2"), idsOf(waves.get(1)));
    }

    /** Planner Prompt few-shot 中"对比 A6L 和 Model 3"案例：4 任务全独立 */
    @Test
    void promptExample_4IndependentTasks() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                new SubTaskPlan.SubTask("t1", "查询 A6L 续航和保养费用", "RELATIONAL_DB", List.of()),
                new SubTaskPlan.SubTask("t2", "查询 Model 3 续航和保养费用", "RELATIONAL_DB", List.of()),
                new SubTaskPlan.SubTask("t3", "A6L 召回公告", "KNOWLEDGE_BASE", List.of()),
                new SubTaskPlan.SubTask("t4", "Model 3 召回公告", "KNOWLEDGE_BASE", List.of())
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(1, waves.size(), "Planner Prompt 示例：4 个独立子任务应单 wave 全并行");
        assertEquals(4, waves.get(0).size());
    }

    /** Planner Prompt few-shot 中"召回->维修攻略"案例：条件依赖 */
    @Test
    void promptExample_conditionalDependency() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                new SubTaskPlan.SubTask("t1", "查我的车的召回", "RELATIONAL_DB", List.of()),
                new SubTaskPlan.SubTask("t2", "针对 t1 召回中的故障查维修攻略", "KNOWLEDGE_BASE", List.of("t1"))
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(2, waves.size(), "条件依赖应严格串行");
    }

    /** 环检测：t1 <-> t2 互相依赖必须抛异常，不能死循环 */
    @Test
    void cyclicDependency_throws() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("t1", "t2"),
                task("t2", "t1")
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> PlannerExecutorService.computeWaves(tasks));
        assertTrue(ex.getMessage().contains("环"), "异常消息应提示环检测");
    }

    /** dependsOn 引用了不存在的 id（LLM 容错）— 应抛环检测异常而非死循环 */
    @Test
    void dependsOnNonExistentId_throws() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                task("t1", "tx-not-exists")
        );

        assertThrows(IllegalStateException.class,
                () -> PlannerExecutorService.computeWaves(tasks));
    }

    /** dependsOn 为 null（LLM 偷懒不输出空数组）— 应等价于无依赖 */
    @Test
    void dependsOnNull_treatedAsNoDeps() {
        List<SubTaskPlan.SubTask> tasks = List.of(
                new SubTaskPlan.SubTask("t1", "q1", "KNOWLEDGE_BASE", null),
                new SubTaskPlan.SubTask("t2", "q2", "KNOWLEDGE_BASE", null)
        );

        List<List<SubTaskPlan.SubTask>> waves = PlannerExecutorService.computeWaves(tasks);

        assertEquals(1, waves.size());
        assertEquals(2, waves.get(0).size());
    }

    // ---------- helpers ----------

    private static SubTaskPlan.SubTask task(String id, String... deps) {
        return new SubTaskPlan.SubTask(id, "query-" + id, "KNOWLEDGE_BASE", List.of(deps));
    }

    private static Set<String> idsOf(List<SubTaskPlan.SubTask> wave) {
        return wave.stream().map(SubTaskPlan.SubTask::id).collect(Collectors.toSet());
    }
}
