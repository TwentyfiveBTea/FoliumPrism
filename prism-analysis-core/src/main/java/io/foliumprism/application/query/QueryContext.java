package io.foliumprism.application.query;

import io.foliumprism.api.query.exception.QueryException;

import java.util.UUID;

import static io.foliumprism.api.query.enums.QueryStatus.CANCELLED;
import static io.foliumprism.api.query.enums.QueryStatus.DENIED;

/**
 * 读者固定已封存的图和一次授权代次。关闭本读者不会使同版本的其他读者失效
 */
final class QueryContext implements AutoCloseable {

    private final QueryAccess access;
    private final UUID grant;
    private volatile QuerySnapshot snapshot;

    QueryContext(QuerySnapshot snapshot, QueryAccess access) {
        this.access = access;
        grant = access.requireGrant();
        if (!snapshot.graph().version().workspace().equals(access.workspace())) {
            throw new QueryException(DENIED);
        }
        this.snapshot = snapshot;
    }

    void check() {
        if (snapshot == null || Thread.currentThread().isInterrupted()) {
            throw new QueryException(CANCELLED);
        }
        if (!grant.equals(access.requireGrant())) {
            throw new QueryException(DENIED);
        }
        // 授权提供方可能在返回前关闭读者，不能继续交付旧引用
        if (snapshot == null) {
            throw new QueryException(CANCELLED);
        }
    }

    QuerySnapshot snapshot() {
        QuerySnapshot value = snapshot;
        check();
        return value;
    }

    @Override
    public void close() {
        snapshot = null;
    }
}
