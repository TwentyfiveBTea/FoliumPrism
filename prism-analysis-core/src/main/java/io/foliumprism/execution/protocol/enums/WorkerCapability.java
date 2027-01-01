package io.foliumprism.execution.protocol.enums;

/**
 * 一次交接只协商一项能力。较新的返回字段不得混入旧能力的封闭响应集合
 */
public enum WorkerCapability {

    /**
     * 仅核验输入槽位
     */
    VERIFY_INPUT,

    /**
     * 提取受限配置投影
     */
    CONFIG_V1,

    /**
     * 提取配置与同模块 Java 声明和调用
     */
    PROJECT_V1,

    /**
     * 在工程能力上增加直接 MVC 注解及来源
     */
    MVC_V1,

    /**
     * 同时交付配置、Java、服务端映射和直接 Feign 客户端声明
     */
    FEIGN_V1
}
