package io.foliumprism.api.query;

/**
 * 可续查的固定条件。记录值相等包含方向、筛选及深度，无法携带任意回调或可变参数
 */
public sealed interface QueryRequest permits SearchQuery, TraceQuery {

    /**
     * 追踪入口或指定的精确标识。条件检索返回空引用
     */
    String id();
}
