package io.foliumprism.api.task.enums;

/**
 * 建议的恢复动作
 */
public enum Recovery {

    /**
     * 没有适用的恢复动作
     */
    NONE,

    /**
     * 修正源码或输入
     */
    FIX_SOURCE,

    /**
     * 提供缺少的配置
     */
    PROVIDE_CONFIG,

    /**
     * 补充已批准的依赖
     */
    PROVIDE_DEPENDENCY,

    /**
     * 核对绑定和冲突
     */
    REVIEW_BINDING,

    /**
     * 核对当前授权
     */
    CHECK_ACCESS,

    /**
     * 检查平台或运行环境
     */
    CHECK_ENVIRONMENT,

    /**
     * 缩小处理范围
     */
    REDUCE_SCOPE,

    /**
     * 经重新检查后另建任务
     */
    RETRY,

    /**
     * 先核实提交结果
     */
    VERIFY_COMMIT
}
