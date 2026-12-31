package io.foliumprism.model.evidence.enums;

/**
 * 直接依据的来源，人工选择与文件位置分别核验
 */
public enum EvidenceOrigin {

    /**
     * 已固定原始字节的 Java 源文件
     */
    SOURCE,

    /**
     * 配置文件获准字段的投影
     */
    CONFIG,

    /**
     * 宿主核准的仓库与服务名称绑定
     */
    MANUAL
}
