package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.QueryRequest;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 同一宿主工作区的短期进度表。一次性领取，只有交付下一页时才登记新句柄
 */
final class CursorStore {

    private static final int MAX_CURSORS = 128;
    private static final long TTL_NANOS = TimeUnit.MINUTES.toNanos(15);
    private final LongSupplier clock;
    private final Map<String, Entry> entries = new HashMap<>();

    /**
     * 每个读者唯一绑定工作区、快照和授权代次。不可变请求值按内容相等比较，集合与参数顺序无关
     */
    record Key(UUID owner, QueryRequest request, QueryLimits limits, String view, UUID runId) {}

    private record Entry(Key key, PageProgress progress, long startNanos) {}

    CursorStore(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized String put(Key key, PageProgress progress) {
        long now = clock.getAsLong();
        expire(now);
        if (entries.size() >= MAX_CURSORS) {
            return null;
        }
        String token;
        do {
            token = UUID.randomUUID().toString();
        } while (entries.putIfAbsent(token, new Entry(key, progress, now)) != null);
        return token;
    }

    synchronized PageProgress take(String token, Key key) {
        expire(clock.getAsLong());
        Entry entry = entries.get(token);
        if (entry == null || !entry.key.equals(key)) {
            throw new QueryException(QueryStatus.INVALID_INPUT);
        }
        entries.remove(token);
        return entry.progress;
    }

    synchronized void discard(String token) {
        entries.remove(token);
    }

    synchronized void release(UUID owner) {
        entries.values().removeIf(entry -> entry.key.owner().equals(owner));
    }

    synchronized void releaseRun(UUID runId) {
        entries.values().removeIf(entry -> runId.equals(entry.key.runId()));
    }

    private void expire(long now) {
        entries.values().removeIf(entry -> now - entry.startNanos >= TTL_NANOS);
    }
}
