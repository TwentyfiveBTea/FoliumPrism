package io.foliumprism.model.entity.enums;

/**
 * HTTP 方法约束的可判定程度
 */
public enum MethodMode {

    /**
     * 声明未限制请求方法
     */
    ANY,

    /**
     * 存在约束但当前无法求值
     */
    UNKNOWN,

    /**
     * 已知的非空请求方法集合
     */
    SET
}
