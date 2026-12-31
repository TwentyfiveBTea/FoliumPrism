package io.foliumprism.resolution;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.Fact;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.enums.State;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static io.foliumprism.api.task.enums.ResourceLimit.OPTIONS;
import static io.foliumprism.resolution.enums.Verdict.*;

/**
 * 同一主体、谓词和声明上下文的单值静态判定。判定前必须提供完整的已知选项，不能预先按展示权限裁剪
 */
public final class Decision implements Fact {

    private static final Pattern SUBJECT = Pattern.compile("(?:occurrence|entity)_[0-9a-f]{64}");
    private static final Pattern PURPOSE = Pattern.compile("[a-zA-Z][a-zA-Z0-9._-]{0,63}");

    private final String subjectId;
    private final RelationKind predicate;
    private final List<?> contextKey;
    private final boolean complete;
    private final String reason;
    private final List<Option> options;
    private final State state;

    private Decision(String subjectId, RelationKind predicate, List<?> contextKey, boolean complete,
                     String reason, List<Option> options, State state) {
        this.subjectId = subjectId;
        this.predicate = predicate;
        this.contextKey = contextKey;
        this.complete = complete;
        this.reason = reason;
        this.options = options;
        this.state = state;
    }

    /**
     * 输入上游提供的稳定原因键和逐目标依据，按完整范围内的所有选项统一判定
     * 超出预算直接失败，不截断为唯一目标
     */
    public static Decision resolve(String subjectId, RelationKind predicate, List<?> contextKey, boolean complete,
                                   String reason, List<Option> options, TaskBudget budget) {
        return resolve(subjectId, predicate, contextKey, complete, false, reason, options, budget);
    }

    /**
     * 冲突信号还可来自同一生效范围内的归属依据，此时可能尚无目标
     *
     * @param complete 已覆盖全部会影响判断的必要范围
     * @param conflict 在逐项评价以外已确定存在相斥依据，不能仅因信息缺失而传入真值
     * @throws TaskException 原始选项数超出任务预算
     * @throws IllegalArgumentException 主体、谓词、目标、上下文或原因键不合法
     */
    public static Decision resolve(String subjectId, RelationKind predicate, List<?> contextKey, boolean complete,
                                   boolean conflict, String reason, List<Option> options, TaskBudget budget) {
        if (!budget.fits(OPTIONS, 0, options.size())) {
            throw new TaskException(TaskCode.RESOURCE_LIMIT);
        }
        if (!predicate.requiresDecision() || !SUBJECT.matcher(subjectId).matches()
                || (predicate == RelationKind.JAVA_CALL) != subjectId.startsWith("occurrence_")
                || !Option.validReason(reason)) {
            throw new IllegalArgumentException("无法构造判定");
        }
        String targetPrefix = switch (predicate) {
            case JAVA_CALL -> "symbol_";
            case HTTP_MATCH -> "entity_";
            case TARGET_SERVICE -> "service_";
            default -> throw new IllegalArgumentException("不支持判定的关系类型");
        };
        Map<String, List<Option>> targets = new TreeMap<>();
        for (Option option : options) {
            if (!option.targetId().startsWith(targetPrefix)) {
                throw new IllegalArgumentException("目标不符合关系类型");
            }
            targets.computeIfAbsent(option.targetId(), ignored -> new ArrayList<>()).add(option);
        }
        List<Option> ordered = targets.values().stream().map(Option::merge).toList();
        List<Option> viable = ordered.stream().filter(option -> option.verdict() != EXCLUDE).toList();
        State state = resolveState(complete, conflict, viable);
        return new Decision(subjectId, predicate, context(contextKey), complete, reason,
                ordered.stream().map(option -> option.project(state)).toList(), state);
    }

    private static State resolveState(boolean complete, boolean conflict, List<Option> viable) {
        if (conflict || viable.stream().anyMatch(option -> option.verdict() == DISPUTED)) {
            return State.CONFLICT;
        }
        if (viable.isEmpty()) {
            return State.UNRESOLVED;
        }
        if (!complete || viable.size() > 1 || viable.getFirst().verdict() == POSSIBLE) {
            return State.CANDIDATE;
        }
        return State.RESOLVED;
    }

    private static List<?> context(List<?> key) {
        if (key.size() != 2 || !(key.getFirst() instanceof String purpose) || !PURPOSE.matcher(purpose).matches()
                || !(key.getLast() instanceof List<?> slot) || slot.size() != 2
                || slot.stream().anyMatch(item -> !(item instanceof Integer index) || index < 0)) {
            throw new IllegalArgumentException("判定上下文须由用途和声明槽位组成");
        }
        return List.of(purpose, List.copyOf(slot));
    }

    public String subjectId() {
        return subjectId;
    }

    public RelationKind predicate() {
        return predicate;
    }

    public List<?> contextKey() {
        return contextKey;
    }

    public boolean complete() {
        return complete;
    }

    public String reason() {
        return reason;
    }

    public List<Option> options() {
        return options;
    }

    public State state() {
        return state;
    }

    @Override
    public RecordType type() {
        return RecordType.DECISION;
    }

    @Override
    public List<?> key() {
        return List.of(subjectId, predicate.name(), contextKey);
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("subject_id", subjectId, "predicate", predicate.name(), "context_key", contextKey,
                "cardinality", "SINGLE", "state", state.name(), "reason", reason,
                "options", options.stream().map(Option::data).toList(), "complete", complete);
    }
}
