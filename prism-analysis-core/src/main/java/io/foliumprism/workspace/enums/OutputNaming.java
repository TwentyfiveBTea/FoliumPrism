package io.foliumprism.workspace.enums;

/**
 * 宿主默认输出目录的展示方式，不参与工作区或快照的身份计算
 */
public enum OutputNaming {

    /**
     * 工作区别名和本地分析开始时间分别附带可延长的短标识
     */
    READABLE,

    /**
     * 沿用两级完整 UUID 目录
     */
    UUID;

    /**
     * 解释宿主已合并的 {@code output.naming}，缺省采用可读目录
     *
     * @param value 配置原值，缺省为空引用
     * @return 目录命名方式
     * @throws IllegalArgumentException 配置值不受支持
     */
    public static OutputNaming from(String value) {
        return switch (value) {
            case null -> READABLE;
            case "readable" -> READABLE;
            case "uuid" -> UUID;
            default -> throw new IllegalArgumentException("不支持的输出命名方式");
        };
    }
}
