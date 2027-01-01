package io.foliumprism.workspace.enums;

/**
 * 单仓配置路径的发现状态，独立于字段投影是否可用
 */
public enum ConfigCoverage {

    /**
     * 尚未核完或受限，不能据此推断文件不存在
     */
    INCOMPLETE,

    /**
     * 已核完全部路径，包含显式空列表和可选候选不存在的情况
     */
    COMPLETE,

    /**
     * 至少一个明确指定的配置文件已确认不存在
     */
    MISSING
}
