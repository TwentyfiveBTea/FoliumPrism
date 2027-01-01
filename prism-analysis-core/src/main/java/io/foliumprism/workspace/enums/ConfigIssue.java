package io.foliumprism.workspace.enums;

import io.foliumprism.api.task.enums.TaskCode;

/**
 * 只记录配置受限原因，不保留表达式、变量名、解析异常或默认值
 */
public enum ConfigIssue {

    /**
     * 不合法的编码或语法
     */
    INVALID(TaskCode.SYNTAX_ERROR),

    /**
     * 首版不支持的配置形式
     */
    UNSUPPORTED(TaskCode.UNRESOLVED_REFERENCE),

    /**
     * 依赖其他环境、加载来源或多文档覆盖
     */
    OVERLAY(TaskCode.UNRESOLVED_REFERENCE),

    /**
     * 配置中存在不允许的构造
     */
    UNSAFE(TaskCode.SYNTAX_ERROR),

    /**
     * 重复声明
     */
    DUPLICATE(TaskCode.BINDING_CONFLICT),

    /**
     * 单文件解析超限
     */
    LIMIT(TaskCode.FILE_LIMIT),

    /**
     * 未提供可核验的引用值
     */
    REFERENCE(TaskCode.MISSING_CONFIG),

    /**
     * 包含未求值的默认值
     */
    DEFAULT(TaskCode.UNRESOLVED_REFERENCE),

    /**
     * 包含多处或嵌套引用
     */
    NESTED(TaskCode.UNRESOLVED_REFERENCE),

    /**
     * 动态表达式
     */
    DYNAMIC(TaskCode.UNRESOLVED_REFERENCE),

    /**
     * 空声明
     */
    EMPTY(TaskCode.MISSING_CONFIG),

    /**
     * 不允许公开的值
     */
    PRIVATE(TaskCode.UNRESOLVED_REFERENCE);

    private final TaskCode code;

    ConfigIssue(TaskCode code) {
        this.code = code;
    }

    /**
     * 沿用宿主的稳定诊断分类，具体受限原因随本次文件投影保留
     */
    public TaskCode code() {
        return code;
    }
}
