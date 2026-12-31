package io.foliumprism.workspace.enums;

/**
 * 文件指纹实际覆盖的内容
 */
public enum FingerprintKind {

    /**
     * 完整源码原始字节
     */
    RAW,

    /**
     * 获准配置字段的规范 JSON 字节
     */
    PROJECTION,

    /**
     * 没有可验证的安全投影，摘要和长度均不公开
     */
    UNAVAILABLE
}
