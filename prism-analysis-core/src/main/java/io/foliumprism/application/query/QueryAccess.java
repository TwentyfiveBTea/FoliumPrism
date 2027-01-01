package io.foliumprism.application.query;

import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.model.evidence.SourceEvidence;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static io.foliumprism.api.query.enums.QueryStatus.DENIED;

/**
 * 由宿主提供的只读权限。grant 返回当前主体与策略的联合代次，撤权时返回空，
 * 主体、范围或字段权限变化必须换代。visible 仅对已授权范围进一步收窄
 */
public record QueryAccess(UUID workspace, Supplier<UUID> grant, Predicate<String> visible,
                          Predicate<SourceEvidence> location, Predicate<SourceEvidence> snippet,
                          BooleanSupplier cancelled) {

    public QueryAccess(UUID workspace, Supplier<UUID> grant, Predicate<String> visible) {
        this(workspace, grant, visible, ignored -> false, ignored -> false, () -> false);
    }

    public QueryAccess {
        Objects.requireNonNull(workspace);
        Objects.requireNonNull(grant);
        Objects.requireNonNull(visible);
        Objects.requireNonNull(location);
        Objects.requireNonNull(snippet);
        Objects.requireNonNull(cancelled);
    }

    UUID requireGrant() {
        UUID current = grant.get();
        if (current == null) {
            throw new QueryException(DENIED);
        }
        return current;
    }

    @Override
    public String toString() {
        return "查询授权已省略";
    }
}
