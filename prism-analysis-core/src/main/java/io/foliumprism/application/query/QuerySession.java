package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.QueryRequest;
import io.foliumprism.api.query.QueryResponse;
import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.query.ResultStream;
import io.foliumprism.query.evidence.EvidenceReader;
import io.foliumprism.query.search.GraphSearch;
import io.foliumprism.query.trace.GraphTrace;
import io.foliumprism.workspace.access.LocalEvidenceAccess;
import io.foliumprism.workspace.input.InputManifest;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.foliumprism.api.query.enums.QueryStatus.*;
import static io.foliumprism.model.evidence.enums.SnippetStatus.*;

/**
 * 同一快照上共享的只读用例。游标只属于本读者，授权、关闭、版本留存和返回额度逐次检查
 */
public final class QuerySession implements AutoCloseable {

    record Local(TaskReceipt receipt, InputManifest manifest, LocalEvidenceAccess evidence, Supplier<String> view) {}

    private static final List<String> KINDS = Stream.concat(Arrays.stream(RecordType.values()),
            Arrays.stream(EntityKind.values())).map(Enum::name).toList();
    private final QueryLimits ceiling;
    private final QueryLimits defaults;
    private final CursorStore cursors;
    private final UUID owner = UUID.randomUUID();
    private final QueryContext context;
    private final QueryAccess access;
    private volatile Local local;

    QuerySession(CursorStore cursors, QuerySnapshot snapshot, QueryAccess access, QueryLimits ceiling, Local local) {
        this.ceiling = ceiling;
        this.defaults = ceiling.withItems(Math.min(ceiling.items(), QueryLimits.defaults().items()));
        this.cursors = cursors;
        this.context = new QueryContext(snapshot, access);
        this.access = access;
        this.local = local;
    }

    /**
     * 查看固定标识、支持类型、分析覆盖与本次读取视图，不重新分析项目
     */
    public QueryResponse open() {
        return open(defaults);
    }

    public QueryResponse open(QueryLimits limits) {
        QueryGuard guard = guard(limits);
        QuerySnapshot snapshot = context.snapshot();
        QueryEnvelope envelope = envelope(snapshot, "open", "UNVERIFIED", guard);
        return QueryEnvelope.deliver(envelope.fields(OK, Map.of("kinds", KINDS,
                "unsupported", List.of("SPRING_BEAN", "MYBATIS", "PAGE", "INTERACTION")), null),
                limits.bytes(), guard);
    }

    public QueryResponse query(SearchQuery query) {
        return query(query, defaults, null);
    }

    /**
     * 按标识或精确条件求交。续查必须沿用同一读者、条件和预算，拒绝过期或已消费的游标
     */
    public QueryResponse query(SearchQuery query, QueryLimits limits, String cursor) {
        return read(query, limits, cursor);
    }

    public QueryResponse trace(TraceQuery query) {
        return trace(query, defaults, null);
    }

    /**
     * 每条路径单独返回。续页复用原判定、遍历进度及累计访问量，不以当页结果数判断唯一性
     */
    public QueryResponse trace(TraceQuery query, QueryLimits limits, String cursor) {
        return read(query, limits, cursor);
    }

    private QueryResponse read(QueryRequest request, QueryLimits limits, String cursor) {
        QueryGuard guard = guard(limits);
        QuerySnapshot snapshot = context.snapshot();
        SemanticGraph graph = snapshot.graph();
        String id = request.id();
        String operation = request instanceof SearchQuery ? "query" : "trace";
        if (id != null && !guard.visible(id)) {
            throw new QueryException(DENIED);
        }
        Local input = local;
        CursorStore.Key key = new CursorStore.Key(owner, request, limits, guard.view(),
                input == null ? null : input.receipt().runId());
        PageProgress progress;
        if (cursor != null) {
            progress = cursors.take(cursor, key);
        } else {
            if (id != null && graph.get(id) == null) {
                QueryEnvelope envelope = envelope(snapshot, operation, "UNVERIFIED", guard);
                return QueryEnvelope.deliver(envelope.fields(NOT_FOUND, Map.of("items", List.of()), null),
                        limits.bytes(), guard);
            }
            ResultStream stream = request instanceof SearchQuery search ? new GraphSearch(graph, search)
                    : new GraphTrace(graph, (TraceQuery) request);
            progress = new PageProgress(stream, limits);
        }
        PageProgress.Page page = progress.read(guard);
        QueryEnvelope envelope = envelope(snapshot, operation, "UNVERIFIED", guard);
        return new PageDelivery(envelope, progress, page).finish(cursors, key, guard);
    }

    /**
     * 原文仅从本任务的本机访问器读取。摘要授权与位置、片段授权互相独立
     */
    public QueryResponse evidence(String id, boolean snippet) {
        return evidence(id, snippet, defaults);
    }

    public QueryResponse evidence(String id, boolean snippet, QueryLimits limits) {
        if (SearchQuery.recordType(id) != RecordType.SOURCE_EVIDENCE) {
            throw new QueryException(INVALID_INPUT);
        }
        QueryGuard guard = guard(limits);
        QuerySnapshot snapshot = context.snapshot();
        if (!guard.visible(id)) {
            throw new QueryException(DENIED);
        }
        SemanticRecord record = snapshot.graph().get(id);
        if (record == null) {
            QueryEnvelope envelope = envelope(snapshot, "evidence", "UNVERIFIED", guard);
            return QueryEnvelope.deliver(envelope.fields(NOT_FOUND, Map.of(), null),
                    limits.bytes(), guard);
        }
        SourceEvidence evidence = (SourceEvidence) record.fact();
        if (!guard.visible(evidence.ownerId())) {
            throw new QueryException(DENIED);
        }
        Predicate<SourceEvidence> file = value -> value.fileId() == null || guard.visible(value.fileId());
        Predicate<SourceEvidence> location = access.location().and(file);
        Local input = local;
        BooleanSupplier authorized = () -> {
            boolean visible = guard.visible(id) && guard.visible(evidence.ownerId());
            guard.verify();
            return visible;
        };
        EvidenceReader.Result result = input == null
                ? EvidenceReader.withLocations(location).detached(evidence, access.workspace(), snippet, authorized)
                : EvidenceReader.local(location, access.snippet().and(file), input.evidence(), guard.remainingMillis())
                        .read(evidence, input.manifest(), input.receipt(), snippet, authorized);
        if (result.data().isEmpty()) {
            throw new QueryException(DENIED);
        }
        boolean verified = result.snippetStatus() == AVAILABLE || result.snippetStatus() == TRUNCATED;
        String source = verified ? "VERIFIED" : result.snippetStatus() == MISMATCH ? "SOURCE_CHANGED" : "UNVERIFIED";
        QueryStatus status = snippet && result.snippetStatus() != AVAILABLE ? PARTIAL : OK;
        return QueryEnvelope.deliver(envelope(snapshot, "evidence", source, guard).fields(status, result.data(), null),
                limits.bytes(), guard);
    }

    private QueryEnvelope envelope(QuerySnapshot snapshot, String operation, String source, QueryGuard guard) {
        Local input = local;
        return new QueryEnvelope(snapshot, operation, guard.view(),
                input == null ? null : input.receipt().runId(), source, guard);
    }

    private String view() {
        Local input = local;
        return input == null ? "DETACHED" : input.view().get();
    }

    private QueryGuard guard(QueryLimits limits) {
        if (limits == null) {
            throw new QueryException(INVALID_INPUT);
        }
        if (!ceiling.permits(limits)) {
            throw new QueryException(RESOURCE_LIMIT);
        }
        QueryGuard guard = new QueryGuard(context::check, access.visible(), access.cancelled(), System::nanoTime);
        guard.bind(this::view, limits);
        return guard;
    }

    @Override
    public void close() {
        context.close();
        local = null;
        cursors.release(owner);
    }
}
