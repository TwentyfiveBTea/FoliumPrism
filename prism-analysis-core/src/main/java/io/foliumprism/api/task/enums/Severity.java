package io.foliumprism.api.task.enums;

/**
 * 诊断严重程度
 */
public enum Severity {

    /**
     * 提示，无需修复
     */
    INFO,

    /**
     * 存在不确定性
     */
    WARN,

    /**
     * 当前对象处理失败
     */
    ERROR,

    /**
     * 必须中止任务
     */
    FATAL
}
