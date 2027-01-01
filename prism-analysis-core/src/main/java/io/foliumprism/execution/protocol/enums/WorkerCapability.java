package io.foliumprism.execution.protocol.enums;

import io.foliumprism.execution.capability.AnalysisPlan;

import java.util.Set;

/**
 * 旧 worker_protocol=1 专用的兼容组合。新能力只在 PrismLink 中注册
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
    FEIGN_V1;

    /**
     * 仅恢复旧请求允许的提取范围。旧版握手、注解白名单和结束帧仍单独核验
     */
    public AnalysisPlan plan() {
        return AnalysisPlan.request(switch (this) {
            case VERIFY_INPUT -> Set.of();
            case CONFIG_V1 -> Set.of("CONFIG");
            case PROJECT_V1 -> Set.of("CONFIG", "JAVA");
            case MVC_V1 -> Set.of("CONFIG", "SPRING_MVC");
            case FEIGN_V1 -> Set.of("CONFIG", "SPRING_MVC", "OPEN_FEIGN");
        });
    }
}
