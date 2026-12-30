package io.foliumprism.api.task.enums;

/**
 * 任务状态与准许的单向转换
 */
public enum TaskState {

    /**
     * 已登记并等待执行
     */
    ACCEPTED,

    /**
     * 正在处理获准输入
     */
    RUNNING,

    /**
     * 已停止接收贡献，正在校验
     */
    VERIFYING,

    /**
     * 完整结果已通过提交检查并生效
     */
    SUCCEEDED,

    /**
     * 已验证局部结果，不推进完整基准
     */
    PARTIAL,

    /**
     * 无法安全完成任务
     */
    FAILED,

    /**
     * 取消先于结果生效
     */
    CANCELLED;

    /**
     * 判断任务是否已结束
     */
    public boolean terminal() {
        return this != ACCEPTED && this != RUNNING && this != VERIFYING;
    }

    /**
     * 只判断状态顺序，成功还须通过宿主的提交检查
     */
    public boolean canMoveTo(TaskState next) {
        return switch (this) {
            case ACCEPTED -> next == RUNNING || next == FAILED || next == CANCELLED;
            case RUNNING -> next == VERIFYING || next == PARTIAL || next == FAILED || next == CANCELLED;
            case VERIFYING -> next == SUCCEEDED || next == PARTIAL || next == FAILED || next == CANCELLED;
            default -> false;
        };
    }
}
