package io.foliumprism.model.entity.enums;

/**
 * 远程访问方式，不保留实际主机、查询参数或完整地址
 */
public enum AddressKind {

    /**
     * 按逻辑服务标识寻址
     */
    SERVICE,

    /**
     * 显式地址直连，需要独立的目标归属依据
     */
    DIRECT,

    /**
     * 地址表达式尚未确定
     */
    UNKNOWN
}
