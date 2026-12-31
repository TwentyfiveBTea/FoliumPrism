package io.foliumprism.model.symbol.enums;

/**
 * 声明的语言绑定质量，独立于框架匹配结论
 */
public enum Binding {

    /**
     * 已核验语言绑定
     */
    VERIFIED,

    /**
     * 只有语法声明，尚未核验绑定
     */
    SYNTAX_ONLY,

    /**
     * 缺少类型信息，仅能建立临时身份
     */
    INCOMPLETE,

    /**
     * 声明间存在冲突，按各自结构来源分别保留
     */
    CONFLICT
}
