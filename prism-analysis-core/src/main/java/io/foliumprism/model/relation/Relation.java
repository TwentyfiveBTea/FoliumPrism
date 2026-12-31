package io.foliumprism.model.relation;

import io.foliumprism.model.Fact;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.State;
import io.foliumprism.resolution.enums.Verdict;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 语义图中的一条有向边。调用点和声明槽位保留在逻辑键中，条件变化只影响修订
 */
public record Relation(RelationKind kind, String fromId, String toId, String siteId, String qualifier,
                       State state, String decisionId, List<Condition> conditions) implements Fact {

    public Relation {
        Objects.requireNonNull(state);
        if (kind.requiresDecision() != (decisionId != null) || state == State.UNRESOLVED
                || decisionId == null && state != State.RESOLVED || qualifier.contains("/") || qualifier.contains("\\")) {
            throw new IllegalArgumentException("关系与判定状态不符");
        }
        conditions = List.copyOf(conditions);
    }

    /**
     * 结构边仍须在图中绑定直接来源
     */
    public static Relation structure(RelationKind kind, String fromId, String toId, String siteId) {
        return new Relation(kind, fromId, toId, siteId, "", State.RESOLVED, null, List.of());
    }

    /**
     * 只接受判定后的原组选项。不同用途的同一主体与目标可拥有独立的边
     */
    public static Relation project(SemanticRecord record, Option option, List<Condition> conditions) {
        if (!(record.fact() instanceof Decision decision) || option.verdict() == Verdict.EXCLUDE) {
            throw new IllegalArgumentException("不能从排除项或非判定记录生成关系");
        }
        int index = Collections.binarySearch(decision.options(), option, Comparator.comparing(Option::targetId));
        if (index < 0 || !option.equals(decision.options().get(index))) {
            throw new IllegalArgumentException("目标未通过本次判定");
        }
        return new Relation(decision.predicate(), decision.subjectId(), option.targetId(), decision.subjectId(),
                record.id(), decision.state(), record.id(), conditions);
    }

    @Override
    public RecordType type() {
        return RecordType.RELATION;
    }

    @Override
    public List<?> key() {
        return List.of(kind.name(), fromId, toId, siteId, qualifier);
    }

    @Override
    public Map<String, ?> data() {
        Map<String, Object> fields = new HashMap<>(Map.of("kind", kind.name(), "from_id", fromId, "to_id", toId,
                "site_id", siteId, "qualifier", qualifier, "state", state.name(),
                "conditions", conditions.stream().map(Condition::tuple).toList()));
        if (decisionId != null) {
            fields.put("decision_id", decisionId);
        }
        return Map.copyOf(fields);
    }
}
