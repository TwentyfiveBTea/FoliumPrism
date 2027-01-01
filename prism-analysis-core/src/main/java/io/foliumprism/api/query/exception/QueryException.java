package io.foliumprism.api.query.exception;

import io.foliumprism.api.query.enums.QueryStatus;

import java.util.Objects;

/**
 * 无法交付查询响应时的稳定状态，拒绝信息不携带受限标识、路径或请求原文
 */
public final class QueryException extends RuntimeException {

    private final QueryStatus status;

    public QueryException(QueryStatus status) {
        super(Objects.requireNonNull(status).name());
        this.status = status;
    }

    public QueryStatus status() {
        return status;
    }
}
