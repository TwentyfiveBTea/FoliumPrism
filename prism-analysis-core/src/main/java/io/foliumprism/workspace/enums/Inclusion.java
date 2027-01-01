package io.foliumprism.workspace.enums;

/**
 * 文件类型及纳入本次清单的依据
 */
public enum Inclusion {

    /**
     * 选定生产源根中的 Java 文件
     */
    JAVA,

    /**
     * 宿主另行授权的生成源码
     */
    GENERATED_JAVA,

    /**
     * 直接传入目录时发现的应用配置
     */
    DEFAULT_CONFIG,

    /**
     * 外置描述明确选择的应用配置
     */
    EXPLICIT_CONFIG;

    /**
     * 发现预算、原始字节指纹及模块源码集合共用同一分类
     */
    public boolean isJavaSource() {
        return this == JAVA || this == GENERATED_JAVA;
    }
}
