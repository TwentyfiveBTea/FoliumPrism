package io.foliumprism.api.query.enums;

/**
 * 查询操作的顶层结果，与单条静态关系的判定状态无关
 */
public enum QueryStatus {

    /**
     * 查询成功，包括有合法续页或命中未解记录
     */
    OK,

    /**
     * 完整可见范围中没有符合条件的记录
     */
    NO_MATCH,

    /**
     * 获准访问的指定对象或版本不存在
     */
    NOT_FOUND,

    /**
     * 无效的请求组合或游标
     */
    INVALID_INPUT,

    /**
     * 当前未提供所要求的分析能力
     */
    UNSUPPORTED,

    /**
     * 授权不可用或在操作期间发生变化
     */
    DENIED,

    /**
     * 结果存在缺口或不可续的截断
     */
    PARTIAL,

    /**
     * 无法在预算内返回安全结果
     */
    RESOURCE_LIMIT,

    /**
     * 查询已取消或上下文已关闭
     */
    CANCELLED,

    /**
     * 查询未能完成
     */
    FAILED
}
