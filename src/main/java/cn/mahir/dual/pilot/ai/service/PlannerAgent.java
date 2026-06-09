package cn.mahir.dual.pilot.ai.service;

import cn.mahir.dual.pilot.ai.model.SubTaskPlan;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * 复杂问题规划 Agent。
 * <p>
 * 将用户的复杂查询拆分为带依赖关系的子任务 DAG，
 * 子任务输出由 LangChain4j Structured Output 强制约束为 {@link SubTaskPlan} 类型。
 * <p>
 * 调用入口由 {@code ChatApplicationService} 在 complexity == COMPLEX 分支触发。
 *
 * @author Mahir
 */
public interface PlannerAgent {

    @SystemMessage(fromResource = "prompts/planner-agent-prompt.txt")
    SubTaskPlan plan(@UserMessage String userQuery);
}
