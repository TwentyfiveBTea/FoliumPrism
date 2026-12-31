package io.foliumprism.model.symbol.enums;

/**
 * Java 声明承担的语法角色
 */
public enum SymbolKind {

    /**
     * 类、接口等类型声明
     */
    TYPE,

    /**
     * 普通方法声明
     */
    METHOD,

    /**
     * 构造器声明，与同名普通方法分开
     */
    CONSTRUCTOR,

    /**
     * 成员字段声明
     */
    FIELD,

    /**
     * 可执行声明的形参
     */
    PARAMETER
}
