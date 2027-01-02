package io.foliumprism.api.task;

import io.foliumprism.api.task.enums.ResourceLimit;

import java.util.EnumMap;
import java.util.Map;

/**
 * 单次任务的不可变预算。请求只能在宿主上限内收紧额度
 */
public final class TaskBudget {

    private final Map<ResourceLimit, Long> limits;

    /**
     * 复制请求覆盖项，拒绝非正数和超过宿主上限的额度
     */
    public TaskBudget(Map<ResourceLimit, Long> limits) {
        this(limits, false);
    }

    private TaskBudget(Map<ResourceLimit, Long> limits, boolean authorized) {
        this.limits = Map.copyOf(limits);
        this.limits.forEach((key, value) -> {
            if (value <= 0 || value > (authorized ? key.ceiling() : key.maximum())) {
                throw new IllegalArgumentException("预算超出允许范围");
            }
        });
    }

    /**
     * 使用宿主默认额度
     */
    public static TaskBudget defaults() {
        return new TaskBudget(Map.of());
    }

    /**
     * 创建更严格的任务预算，保留其他限制
     */
    public TaskBudget with(ResourceLimit key, long value) {
        if (value > limit(key)) {
            throw new IllegalArgumentException("不能放宽预算");
        }
        EnumMap<ResourceLimit, Long> updated = new EnumMap<>(ResourceLimit.class);
        updated.putAll(limits);
        updated.put(key, value);
        return authorized(updated);
    }

    /**
     * 返回给定资源的有效额度
     */
    public long limit(ResourceLimit key) {
        return limits.getOrDefault(key, (long) key.maximum());
    }

    /**
     * 分配前扣除已用量再比较，避免累加溢出
     */
    public boolean fits(ResourceLimit key, long used, long additional) {
        return used >= 0 && additional >= 0 && additional <= limit(key) - used;
    }

    /**
     * 逐项核对阶段预算没有超过既有授权
     */
    public boolean covers(TaskBudget request) {
        for (ResourceLimit key : ResourceLimit.values()) {
            if (request.limit(key) > limit(key)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 供受信宿主固定已复核的额度，不直接接收外部请求
     */
    public static TaskBudget authorized(Map<ResourceLimit, Long> grants) {
        return new TaskBudget(grants, true);
    }

    /**
     * 返回不可变的显式额度，未指定项沿用原默认值
     */
    public Map<ResourceLimit, Long> limits() {
        return limits;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TaskBudget budget && limits.equals(budget.limits);
    }

    @Override
    public int hashCode() {
        return limits.hashCode();
    }

    @Override
    public String toString() {
        return "TaskBudget[limits=" + limits + "]";
    }
}
