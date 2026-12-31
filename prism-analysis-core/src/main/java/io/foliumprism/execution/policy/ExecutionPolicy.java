package io.foliumprism.execution.policy;

import static io.foliumprism.api.task.enums.ResourceLimit.CLEANUP_MILLIS;

/**
 * 单个受信宿主的不可变执行策略。初始化时只允许收紧已经核定的上限
 * 当前发现与读取共用一路许可，预检和模块交付共用独立的单进程额度
 *
 * @param maxInFlight 宿主在途分析任务上限，含排队、校验和回收
 * @param maxPerWorkspace 单工作区上限，不能超过宿主上限
 * @param processingParallelism 同时发现及处理输入的任务数
 * @param shutdownMillis 宿主关闭共享的等待上限，单位为毫秒
 */
public record ExecutionPolicy(int maxInFlight, int maxPerWorkspace, int processingParallelism, int shutdownMillis) {

    private static final int HOST_LIMIT = 4;
    private static final int WORKSPACE_LIMIT = 2;
    private static final int PROCESSING_LIMIT = 1;

    public ExecutionPolicy {
        if (maxInFlight < 1 || maxInFlight > HOST_LIMIT
                || maxPerWorkspace < 1 || maxPerWorkspace > Math.min(WORKSPACE_LIMIT, maxInFlight)
                || processingParallelism < 1 || processingParallelism > PROCESSING_LIMIT
                || shutdownMillis < 1 || shutdownMillis > CLEANUP_MILLIS.maximum()) {
            throw new IllegalArgumentException("无效的宿主执行策略");
        }
    }

    /**
     * 返回首版执行上限，目标仓库和任务请求不能修改宿主策略
     */
    public static ExecutionPolicy defaults() {
        return new ExecutionPolicy(HOST_LIMIT, WORKSPACE_LIMIT, PROCESSING_LIMIT, CLEANUP_MILLIS.maximum());
    }
}
