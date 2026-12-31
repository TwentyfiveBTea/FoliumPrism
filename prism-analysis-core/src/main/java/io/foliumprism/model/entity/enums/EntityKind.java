package io.foliumprism.model.entity.enums;

/**
 * 首版框架实体，独立于 Java 声明
 */
public enum EntityKind {

    /**
     * 声明远程客户端的接口
     */
    FEIGN_CLIENT,

    /**
     * 客户端方法展开的一项远程请求
     */
    FEIGN_REQUEST,

    /**
     * 声明服务端处理方法的控制器
     */
    CONTROLLER,

    /**
     * 处理方法展开的一项 HTTP 端点
     */
    HTTP_ENDPOINT
}
