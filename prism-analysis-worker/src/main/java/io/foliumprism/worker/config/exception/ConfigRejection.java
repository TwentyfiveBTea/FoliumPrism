package io.foliumprism.worker.config.exception;

/**
 * 单份配置无法安全投影时的固定分类，不携带解析器原始异常及输入上下文
 */
public final class ConfigRejection extends RuntimeException {

    private final String reason;

    public ConfigRejection(String reason) {
        this.reason = reason;
    }

    /**
     * 供响应白名单复核的原因码
     */
    public String reason() {
        return reason;
    }
}
