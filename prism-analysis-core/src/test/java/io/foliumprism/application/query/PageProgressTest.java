package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.query.QueryControl;
import io.foliumprism.query.ResultStream;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.query.enums.QueryStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class PageProgressTest {

    private static ResultStream stream(int n) {
        return new ResultStream() {

            private int index;

            @Override
            public Map<String, Object> next(QueryControl control) {
                if (index == n) {
                    return null;
                }
                control.visitEdge();
                return Map.of("id", ++index, "path", List.of("one", "two"));
            }

            @Override
            public long retainedBytes() {
                return 32;
            }
        };
    }

    @Test
    void sameViewDoesNotOverrideRevocationDuringDeliveryCheck() {
        AtomicBoolean allowed = new AtomicBoolean(true);
        AtomicBoolean revoke = new AtomicBoolean();
        QueryGuard guard = new QueryGuard(() -> {
            if (!allowed.get()) {
                throw new QueryException(DENIED);
            }
        }, id -> true, () -> false, () -> 0);
        guard.bind(() -> {
            if (revoke.get()) {
                allowed.set(false);
            }
            return "CURRENT";
        }, QueryLimits.defaults());
        guard.verify();
        revoke.set(true);
        assertEquals(DENIED, assertThrows(QueryException.class, guard::verify).status());
    }

    @Test
    void elapsedTimeSurvivesResumeAndChangingViewPreventsDelivery() {
        AtomicLong clock = new AtomicLong();
        AtomicReference<String> view = new AtomicReference<>("CURRENT");
        QueryLimits limits = new QueryLimits(1, 3, 2, 512, 5, 10);
        PageProgress progress = new PageProgress(stream(3), limits);
        QueryGuard first = new QueryGuard(() -> {}, id -> true, () -> false, clock::get);
        first.bind(view::get, limits);
        assertTrue(progress.read(first).more());
        clock.set(9_000_000L);
        progress.save(first);
        clock.set(20_000_000L);
        QueryGuard next = new QueryGuard(() -> {}, id -> true, () -> false, clock::get);
        next.bind(view::get, limits);
        assertTrue(progress.read(next).more());
        view.set("HISTORICAL");
        assertEquals(INVALID_INPUT, assertThrows(QueryException.class, next::verify).status());
        clock.addAndGet(1_000_000L);
        assertEquals(RESOURCE_LIMIT, assertThrows(QueryException.class, next::check).status());
    }

    @Test
    void boundedPagesReusePeekAndChargeEveryVisitedEdgeOnce() {
        for (QueryLimits limits : List.of(new QueryLimits(1, 10, 10, 512, 3, 100),
                new QueryLimits(10, 3, 10, 512, 3, 100), new QueryLimits(10, 10, 2, 512, 3, 100))) {
            PageProgress progress = new PageProgress(stream(4), limits);
            for (int i = 1; i <= 3; i++) {
                QueryGuard guard = new QueryGuard(() -> {}, id -> true, () -> false, () -> 0);
                PageProgress.Page page = progress.read(guard);
                progress.save(guard);
                assertEquals(i, page.items().getFirst().get("id"));
                assertEquals(1, page.items().size());
                assertEquals(i < 3, page.more());
                if (i == 3) {
                    assertEquals("EDGE_LIMIT", page.reason());
                }
            }
        }
    }

    @Test
    void oversizedItemAndInvalidBudgetsNeverLoop() {
        QueryLimits limits = new QueryLimits(2, 3, 3, 8, 2, 10);
        PageProgress progress = new PageProgress(stream(1), limits);
        PageProgress.Page page = progress.read(new QueryGuard(() -> {}, id -> true, () -> false, () -> 0));
        assertFalse(page.more());
        assertEquals("ITEM_TOO_LARGE", page.reason());
        assertTrue(page.items().isEmpty());
        assertEquals(100, QueryLimits.defaults().items());
        assertThrows(IllegalArgumentException.class, () -> QueryLimits.defaults().withItems(501));
        assertThrows(IllegalArgumentException.class, () -> new QueryLimits(1, 1, 1, 1, 20001, 1));
    }

    @Test
    void timeoutAndCancellationInterruptEvenFilteredScans() {
        AtomicLong clock = new AtomicLong();
        QueryGuard guard = new QueryGuard(() -> {}, id -> false, () -> false, clock::get);
        assertFalse(guard.visible("private"));
        assertTrue(guard.restricted());
        clock.set(10_000_000_000L);
        assertEquals(RESOURCE_LIMIT, assertThrows(QueryException.class, guard::check).status());
        assertEquals(CANCELLED, assertThrows(QueryException.class,
                () -> new QueryGuard(() -> {}, id -> true, () -> true, clock::get).check()).status());
    }
}
