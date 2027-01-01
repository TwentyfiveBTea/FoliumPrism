package io.foliumprism.api.query;

import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.enums.State;

import java.util.Set;

/**
 * 从一个可遍历的记录开始，按实际边数限制深度。空筛选表示全部可见种类或状态
 */
public record TraceQuery(String id, boolean reverse, int depth, Set<RelationKind> relations, Set<State> states)
        implements QueryRequest {

    private static final int DEFAULT_DEPTH = 6;
    private static final int MAX_DEPTH = 12;
    private static final Set<RecordType> ENTRIES = Set.of(RecordType.SYMBOL, RecordType.OCCURRENCE,
            RecordType.SERVICE, RecordType.ENTITY);

    public TraceQuery {
        relations = Set.copyOf(relations);
        states = Set.copyOf(states);
        if (!ENTRIES.contains(SearchQuery.recordType(id)) || depth < 1 || depth > MAX_DEPTH
                || states.contains(State.UNRESOLVED)) {
            throw new IllegalArgumentException("追踪入口、深度或关系状态无效");
        }
    }

    public static TraceQuery forward(String id) {
        return new TraceQuery(id, false, DEFAULT_DEPTH, Set.of(), Set.of());
    }

    public static TraceQuery reverse(String id) {
        return new TraceQuery(id, true, DEFAULT_DEPTH, Set.of(), Set.of());
    }
}
