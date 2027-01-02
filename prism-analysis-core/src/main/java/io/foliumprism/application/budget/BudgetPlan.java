package io.foliumprism.application.budget;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.workspace.discovery.ProjectScale;

import java.util.Map;
import java.util.Set;

/**
 * 可重现的预算评估。额度是上限，并非耗时或堆占用的预测值，缺口不等于超限
 */
public record BudgetPlan(ProjectScale scale, TaskBudget limits, Map<ResourceLimit, String> sources,
                         Set<String> blockers) {

    public BudgetPlan {
        sources = Map.copyOf(sources);
        blockers = Set.copyOf(blockers);
    }

    /**
     * 只检查清单阶段已知的必要条件，实际资源仍由宿主逐项预留
     */
    public TaskBudget requireUsable() {
        if (!blockers.isEmpty()) {
            throw new IllegalStateException("当前资源不足");
        }
        return limits;
    }
}
