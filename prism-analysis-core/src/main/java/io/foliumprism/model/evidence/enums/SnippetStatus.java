package io.foliumprism.model.evidence.enums;

/**
 * 本次原文回查的披露结果，与静态关系判定无关
 */
public enum SnippetStatus {

    /**
     * 已授权且可完整展示
     */
    AVAILABLE,

    /**
     * 超过片段预算，仅返回完整字符构成的前缀
     */
    TRUNCATED,

    /**
     * 未授权或无法安全披露
     */
    RESTRICTED,

    /**
     * 原版本不可取得
     */
    UNAVAILABLE,

    /**
     * 可用字节与该证据要求的文件身份或内容指纹不符
     */
    MISMATCH
}
