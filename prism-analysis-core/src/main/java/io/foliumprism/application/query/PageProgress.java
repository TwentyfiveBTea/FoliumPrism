package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.query.ResultStream;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 流式读一页并前瞻一项。因响应头或页界退回的完整项按原序先消费，不重新扫描或重复计费
 */
final class PageProgress {

    private static final int MAX_PROGRESS_BYTES = 1024 * 1024;
    private static final int OVERHEAD_BYTES = 1024;
    private static final int ENTRY_OVERHEAD_BYTES = 32;
    private final ResultStream stream;
    private final QueryLimits limits;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private long retained;
    private long nanos;
    private int visits;
    private boolean restricted;

    record Page(List<Map<String, Object>> items, boolean more, String reason) {}

    PageProgress(ResultStream stream, QueryLimits limits) {
        this.stream = stream;
        this.limits = limits;
        nanos = TimeUnit.MILLISECONDS.toNanos(limits.millis());
        visits = limits.visits();
    }

    /**
     * 页内按路径逐次计入节点、边与字节。跨页只扣首次访问的边，终止时仍保留已完成的项
     */
    Page read(QueryGuard guard) {
        guard.resume(nanos, visits, restricted);
        List<Map<String, Object>> items = new ArrayList<>();
        int nodes = 0;
        int edges = 0;
        long bytes = 0;
        while (true) {
            guard.check();
            Map<String, Object> item;
            try {
                item = pending.isEmpty() ? stream.next(guard) : pop();
            } catch (QueryException failure) {
                if (failure.status() != QueryStatus.RESOURCE_LIMIT || guard.remainingNanos() <= 0) {
                    throw failure;
                }
                return new Page(items, false, "EDGE_LIMIT");
            }
            if (item == null) {
                return new Page(items, false, null);
            }
            int length = item.get("path") instanceof List<?> path ? path.size()
                    : item.containsKey("from_id") ? 1 : 0;
            nodes += length + 1;
            edges += length;
            long size = CanonicalJson.sizeWithin(item, limits.bytes());
            if (size < 0 || length + 1 > limits.nodes() || length > limits.edges()) {
                return new Page(items, false, "ITEM_TOO_LARGE");
            }
            bytes += size + (items.isEmpty() ? 0 : 1);
            if (items.size() == limits.items() || nodes > limits.nodes() || edges > limits.edges()
                    || bytes > limits.bytes()) {
                return push(item) ? new Page(items, true, "PAGE_LIMIT")
                        : new Page(items, false, "CURSOR_LIMIT");
            }
            items.add(item);
        }
    }

    void save(QueryGuard guard) {
        nanos = guard.remainingNanos();
        visits = guard.visitsLeft();
        restricted = guard.restricted();
    }

    boolean push(Map<String, Object> item) {
        long available = MAX_PROGRESS_BYTES - OVERHEAD_BYTES - stream.retainedBytes() - retained - ENTRY_OVERHEAD_BYTES;
        if (available < 0 || CanonicalJson.sizeWithin(item, available) < 0) {
            return false;
        }
        byte[] value = CanonicalJson.bytes(item);
        pending.addFirst(value);
        retained += value.length + ENTRY_OVERHEAD_BYTES;
        return true;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pop() {
        byte[] value = pending.removeFirst();
        retained -= value.length + ENTRY_OVERHEAD_BYTES;
        return (Map<String, Object>) CanonicalJson.parse(value);
    }
}
