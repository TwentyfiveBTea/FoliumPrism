package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.query.QueryControl;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static io.foliumprism.api.query.enums.QueryStatus.CANCELLED;
import static io.foliumprism.api.query.enums.QueryStatus.INVALID_INPUT;
import static io.foliumprism.api.query.enums.QueryStatus.RESOURCE_LIMIT;

/**
 * 每次交付用当前授权重新守卫，续查只继承计量值，不持有上次请求的回调
 */
final class QueryGuard implements QueryControl {

    private final Runnable authorize;
    private final Predicate<String> visible;
    private final BooleanSupplier cancelled;
    private final LongSupplier clock;
    private final long start;
    private Supplier<String> currentView;
    private String view;
    private long nanos = TimeUnit.MILLISECONDS.toNanos(QueryLimits.MAX_MILLIS);
    private int remaining;
    private boolean restricted;

    QueryGuard(Runnable authorize, Predicate<String> visible, BooleanSupplier cancelled, LongSupplier clock) {
        this.authorize = authorize;
        this.visible = visible;
        this.cancelled = cancelled;
        this.clock = clock;
        start = clock.getAsLong();
    }

    /**
     * 以请求开始时的视图绑定续页和信封。交付前及读取原文时还需重新核对任务保留和原授权
     */
    void bind(Supplier<String> current, QueryLimits limits) {
        nanos = TimeUnit.MILLISECONDS.toNanos(limits.millis());
        check();
        currentView = current;
        view = current.get();
        check();
    }

    String view() {
        return view;
    }

    void verify() {
        check();
        if (!view.equals(currentView.get())) {
            throw new QueryException(INVALID_INPUT);
        }
        // 读取任务视图也可能与查询授权变更并发，交付前复核另一侧
        check();
    }

    void resume(long nanos, int visits, boolean restricted) {
        this.nanos = nanos;
        this.remaining = visits;
        this.restricted = restricted;
        check();
    }

    long remainingNanos() {
        return nanos - (clock.getAsLong() - start);
    }

    long remainingMillis() {
        check();
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos()));
    }

    int visitsLeft() {
        return remaining;
    }

    boolean restricted() {
        return restricted;
    }

    @Override
    public void check() {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new QueryException(CANCELLED);
        }
        authorize.run();
        if (remainingNanos() <= 0) {
            throw new QueryException(RESOURCE_LIMIT);
        }
    }

    @Override
    public void visitEdge() {
        check();
        if (remaining == 0) {
            throw new QueryException(RESOURCE_LIMIT);
        }
        remaining--;
    }

    @Override
    public boolean visible(String id) {
        check();
        boolean allowed = visible.test(id);
        restricted |= !allowed;
        return allowed;
    }
}
