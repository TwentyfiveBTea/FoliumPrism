package io.foliumprism.api.query;

/**
 * 前四项限制单页，后两项限制一次查询跨页的总访问和执行耗时，宿主只能收紧
 */
public record QueryLimits(int items, int nodes, int edges, int bytes, int visits, int millis) {

    private static final int DEFAULT_ITEMS = 100;
    private static final int MAX_ITEMS = 500;
    private static final int MAX_NODES = 1000;
    private static final int MAX_EDGES = 2000;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_VISITS = 20_000;
    public static final int MAX_MILLIS = 10_000;

    public QueryLimits {
        if (items < 1 || items > MAX_ITEMS || nodes < 1 || nodes > MAX_NODES
                || edges < 1 || edges > MAX_EDGES || bytes < 1 || bytes > MAX_BYTES
                || visits < 1 || visits > MAX_VISITS || millis < 1 || millis > MAX_MILLIS) {
            throw new IllegalArgumentException("查询预算超出可用范围");
        }
    }

    public static QueryLimits defaults() {
        return new QueryLimits(DEFAULT_ITEMS, MAX_NODES, MAX_EDGES, MAX_BYTES, MAX_VISITS, MAX_MILLIS);
    }

    public QueryLimits withItems(int size) {
        return new QueryLimits(size, nodes, edges, bytes, visits, millis);
    }
}
