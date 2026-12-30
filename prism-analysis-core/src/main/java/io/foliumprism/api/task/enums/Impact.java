package io.foliumprism.api.task.enums;

/**
 * 诊断影响层级
 */
public enum Impact {

    /**
     * 单个字段
     */
    FIELD,

    /**
     * 单条记录
     */
    RECORD,

    /**
     * 单个文件
     */
    FILE,

    /**
     * 单个模块
     */
    MODULE,

    /**
     * 选定范围
     */
    SCOPE,

    /**
     * 整个任务
     */
    TASK
}
