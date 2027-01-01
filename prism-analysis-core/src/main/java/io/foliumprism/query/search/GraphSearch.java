package io.foliumprism.query.search;

import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.query.QueryControl;
import io.foliumprism.query.ResultStream;
import io.foliumprism.resolution.Decision;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.foliumprism.model.enums.RecordType.*;

/**
 * 在单版只读图上按保存值精确检索。按标识直取，组合查询按记录类型索引逐项求交
 * 跨页仅保留索引位置，不缓存命中项、权限或整份结果
 */
public final class GraphSearch implements ResultStream {

    /**
     * 固定状态、查询对象及最多三个只读视图的预留字节，字符串负载另计
     */
    private static final long CURSOR_BYTES = 512;
    private final SemanticGraph graph;
    private final SearchQuery query;
    private final List<List<SemanticRecord>> groups = new ArrayList<>();
    private int group;
    private int offset;

    public GraphSearch(SemanticGraph graph, SearchQuery query) {
        this.graph = graph;
        this.query = query;
        // 在访问图之前统一拒绝敏感名称，防止用精确查询判断该值是否存在
        if (query.service() != null && DisclosurePolicy.restrictedMapping("value", query.service())) {
            throw new QueryException(QueryStatus.DENIED);
        }
        if (query.id() != null) {
            SemanticRecord record = graph.get(query.id());
            if (record != null) {
                groups.add(List.of(record));
            }
        } else if (query.kind() != null) {
            // 已验证的类型中，四种实体共用 ENTITY 索引
            RecordType type = ENTITY;
            for (RecordType candidate : RecordType.values()) {
                if (candidate.name().equals(query.kind())) {
                    type = candidate;
                    break;
                }
            }
            groups.add(graph.records(type));
        } else {
            groups.add(graph.records(ENTITY));
            if (query.path() == null) {
                if (query.signature() == null) {
                    groups.add(graph.records(SERVICE));
                }
                if (query.service() == null) {
                    groups.add(graph.records(SYMBOL));
                }
            }
        }
    }

    @Override
    public Map<String, Object> next(QueryControl control) {
        while (group < groups.size()) {
            List<SemanticRecord> records = groups.get(group);
            while (offset < records.size()) {
                control.check();
                SemanticRecord record = records.get(offset++);
                if (record.fact() instanceof Relation) {
                    control.visitEdge();
                }
                if (matches(record, control)) {
                    return new SearchRow(graph, control).project(record);
                }
            }
            group++;
            offset = 0;
        }
        return null;
    }

    private boolean matches(SemanticRecord record, QueryControl control) {
        if (record.fact() instanceof Entity entity && query.kind() != null
                && !ENTITY.name().equals(query.kind()) && !entity.kind().name().equals(query.kind())) {
            return false;
        }
        if (!control.visible(record.id()) || !visibleReferences(record, control)) {
            return false;
        }
        if (query.path() != null && (!(record.fact() instanceof Entity entity)
                || !query.path().equals(entity.fullPath()))) {
            return false;
        }
        if (query.signature() != null) {
            Symbol declaration = switch (record.fact()) {
                case Symbol symbol -> symbol;
                case Entity entity when control.visible(entity.ownerId()) ->
                        (Symbol) graph.get(entity.ownerId()).fact();
                default -> null;
            };
            if (declaration == null || !query.signature().equals(signature(declaration))) {
                return false;
            }
        }
        return query.service() == null || switch (record.fact()) {
            case Service service -> service.names().contains(query.service());
            case Entity entity -> matchesService(entity, control);
            default -> false;
        };
    }

    /**
     * 依赖主体才能解释的记录不能独立披露，关系还要求起终点、位置和原判定全部可见
     */
    private static boolean visibleReferences(SemanticRecord record, QueryControl control) {
        return switch (record.fact()) {
            case SourceEvidence evidence -> control.visible(evidence.ownerId());
            case ModelDiagnostic diagnostic -> control.visible(diagnostic.subjectId());
            case Decision decision -> control.visible(decision.subjectId());
            case Relation relation -> control.visible(relation.fromId()) && control.visible(relation.toId())
                    && control.visible(relation.siteId())
                    && (relation.decisionId() == null || control.visible(relation.decisionId()));
            default -> true;
        };
    }

    /**
     * 端点按已绑定的服务身份取名。Feign 只查服务寻址声明，不按同名猜测目标归属
     */
    private boolean matchesService(Entity entity, QueryControl control) {
        return switch (entity.kind()) {
            case CONTROLLER, HTTP_ENDPOINT -> control.visible(entity.serviceId())
                    && ((Service) graph.get(entity.serviceId()).fact()).names().contains(query.service());
            case FEIGN_CLIENT -> entity.addressKind() == AddressKind.SERVICE
                    && Service.validName(entity.nameRef()) && query.service().equals(entity.nameRef());
            case FEIGN_REQUEST -> {
                if (!control.visible(entity.clientId())) {
                    yield false;
                }
                Entity client = (Entity) graph.get(entity.clientId()).fact();
                yield matchesService(client, control) && query.service().equals(entity.targetRef());
            }
        };
    }

    static String signature(Symbol symbol) {
        String name = symbol.owner().equals("<default>") ? symbol.name() : symbol.owner() + "." + symbol.name();
        return switch (symbol.kind()) {
            case METHOD, CONSTRUCTOR -> name + "(" + String.join(",", symbol.signature()) + ")";
            default -> name;
        };
    }

    @Override
    public long retainedBytes() {
        long bytes = CURSOR_BYTES;
        for (String value : new String[]{query.id(), query.kind(), query.service(), query.path(), query.signature()}) {
            if (value != null) {
                bytes += (long) Character.BYTES * value.length();
            }
        }
        return bytes;
    }
}
