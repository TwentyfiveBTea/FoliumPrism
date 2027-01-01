package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.query.QueryControl;
import io.foliumprism.query.ResultStream;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class CursorStoreTest {

    private final AtomicLong clock = new AtomicLong();
    private final CursorStore store = new CursorStore(clock::get);
    private final UUID owner = UUID.randomUUID();
    private final QueryLimits limits = QueryLimits.defaults();
    private final CursorStore.Key key = new CursorStore.Key(owner, SearchQuery.byKind("SERVICE"), limits, "DETACHED", null);
    private final PageProgress state = new PageProgress(new ResultStream() {

        @Override
        public Map<String, Object> next(QueryControl control) {
            return null;
        }

        @Override
        public long retainedBytes() {
            return 0;
        }
    }, limits);

    @Test
    void releaseDropsOnlyTheSelectedRun() {
        UUID run = UUID.randomUUID();
        CursorStore.Key local = new CursorStore.Key(owner, key.request(), limits, "CURRENT", run);
        String removed = store.put(local, state);
        String kept = store.put(key, state);
        store.releaseRun(run);
        assertThrows(QueryException.class, () -> store.take(removed, local));
        assertSame(state, store.take(kept, key));
    }

    @Test
    void tokenBindsReaderQueryAndPageSizeAndRotates() {
        String cursor = store.put(key, state);
        assertNotNull(cursor);
        assertThrows(QueryException.class, () -> store.take(cursor,
                new CursorStore.Key(owner, key.request(), limits.withItems(1), "DETACHED", null)));
        assertThrows(QueryException.class, () -> store.take(cursor,
                new CursorStore.Key(owner, SearchQuery.byKind("SYMBOL"), limits, "DETACHED", null)));
        assertThrows(QueryException.class, () -> store.take(cursor,
                new CursorStore.Key(UUID.randomUUID(), key.request(), limits, "DETACHED", null)));
        assertSame(state, store.take(cursor, key));
        assertThrows(QueryException.class, () -> store.take(cursor, key));
        String rotated = store.put(key, state);
        assertNotEquals(cursor, rotated);
        store.release(owner);
        assertThrows(QueryException.class, () -> store.take(rotated, key));
    }

    @Test
    void perWorkspaceLimitAndMonotonicExpiry() {
        String first = store.put(key, state);
        for (int i = 1; i < 128; i++) {
            assertNotNull(store.put(key, state));
        }
        clock.set(TimeUnit.MINUTES.toNanos(15) - 1);
        assertNull(store.put(key, state));
        clock.incrementAndGet();
        assertThrows(QueryException.class, () -> store.take(first, key));
        assertNotNull(store.put(key, state));
    }
}
