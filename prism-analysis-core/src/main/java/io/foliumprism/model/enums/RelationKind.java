package io.foliumprism.model.enums;

/**
 * 有向关系的语义及判定要求
 */
public enum RelationKind {

    /**
     * 调用方包含一次调用
     */
    CONTAINS,

    /**
     * 调用点引用客户端方法
     */
    JAVA_CALL,

    /**
     * 客户端方法声明远程请求
     */
    DECLARES_REQUEST,

    /**
     * 远程请求的目标服务
     */
    TARGET_SERVICE,

    /**
     * 远程请求与处理端点的匹配
     */
    HTTP_MATCH,

    /**
     * 端点由对应方法声明处理
     */
    HANDLED_BY,

    /**
     * 配置作用于服务或框架实体
     */
    CONFIGURES;

    /**
     * 这三类边必须由同主体、同谓词的判定产生
     */
    public boolean requiresDecision() {
        return this == JAVA_CALL || this == TARGET_SERVICE || this == HTTP_MATCH;
    }
}
