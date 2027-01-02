package io.foliumprism.model.graph;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.Basis;
import io.foliumprism.model.Fact;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;
import java.util.stream.Stream;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;
import static io.foliumprism.resolution.enums.State.*;
import static io.foliumprism.resolution.enums.Verdict.EXCLUDE;

/**
 * 任务内串行组装，不注册全局状态。所有计数含自动投影的记录，不能裁剪选择范围来满足预算
 */
final class GraphBuilder {

    private final ModelVersion version;
    private final TaskBudget budget;
    private final Runnable check;
    private final Map<String, SemanticRecord> records = new TreeMap<>();
    private final LongPredicate reserve;
    private final AtomicReference<Throwable> rejection = new AtomicReference<>();
    private boolean sealed;
    private int relations;
    private long bytes;

    GraphBuilder(ModelVersion version, TaskBudget budget, Runnable check, LongPredicate reserve) {
        this.reserve = reserve;
        this.version = version;
        this.budget = budget;
        this.check = check;
    }

    /**
     * 接收器只在同步贡献期间开放。保留首次拒绝，防止贡献方捕获异常后继续交付残缺的事实
     */
    Map<String, SemanticRecord> collect(SemanticGraph.Contributions inputs) {
        checkpoint();
        List<SemanticRecord> decisions = new ArrayList<>();
        Thread owner = Thread.currentThread();
        try {
            inputs.produce(record -> receive(record, owner, decisions));
        } finally {
            sealed = true;
        }
        checkRejection();
        new GraphValidator(records, this::checkpoint).validate();
        for (SemanticRecord record : decisions) {
            checkpoint();
            project(record, (Decision) record.fact());
        }
        return records;
    }

    SemanticGraph.Usage usage() {
        return new SemanticGraph.Usage(records.size(), relations, bytes);
    }

    private void receive(SemanticRecord record, Thread owner, List<SemanticRecord> decisions) {
        checkRejection();
        try {
            if (Thread.currentThread() != owner || sealed) {
                throw new IllegalStateException("只能在本轮收集期间同步提交事实");
            }
            if (record.fact() instanceof Relation edge && edge.kind().requiresDecision()) {
                throw new IllegalArgumentException("判定边只能由原始判定投影");
            }
            if (add(record) && record.fact() instanceof Decision) {
                decisions.add(record);
            }
        } catch (RuntimeException | Error failure) {
            rejection.compareAndSet(null, failure);
            throw failure;
        }
    }

    private void checkRejection() {
        Throwable failure = rejection.get();
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private boolean add(SemanticRecord record) {
        checkpoint();
        if (!record.version().equals(version)) {
            throw new IllegalArgumentException("不能混用工作区或输入版本");
        }
        SemanticRecord existing = records.get(record.id());
        if (existing != null) {
            if (!existing.revision().equals(record.revision())) {
                throw new IllegalArgumentException("同一逻辑身份存在冲突修订");
            }
            return false;
        }
        Fact fact = record.fact();
        if (!budget.fits(RECORDS, records.size(), 1)
                || fact instanceof Relation && !budget.fits(RELATIONS, relations, 1)
                || fact instanceof Decision decision && !budget.fits(OPTIONS, 0, decision.options().size())) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        // 以可复算的规范负载字节计费，索引还受独立条数约束，不声称这是 JVM 堆占用
        long size = CanonicalJson.sizeWithin(List.of(record.id(), record.revision().revisionId(), fact.key(),
                fact.data(), fact.location(), record.basis().projection()), budget.limit(MEMORY_BYTES) - bytes);
        if (size < 0 || !reserve.test(size)) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        if (fact instanceof Relation) {
            relations++;
        }
        bytes += size;
        records.put(record.id(), record);
        return true;
    }

    private void project(SemanticRecord record, Decision decision) {
        Basis projected = Basis.derive("decision.projection", "1", List.of(), List.of(record));
        for (Option option : decision.options()) {
            checkpoint();
            if (option.verdict() != EXCLUDE) {
                List<Condition> conditions = decision.predicate() != RelationKind.HTTP_MATCH ? List.of()
                        : Stream.of(decision.subjectId(), option.targetId())
                        .map(id -> records.get(id).fact()).filter(Entity.class::isInstance).map(Entity.class::cast)
                        .flatMap(entity -> entity.conditions().stream()).distinct().toList();
                add(version.record(Relation.project(record, option, conditions), projected));
            }
        }
        if (decision.state() == UNRESOLVED || decision.state() == CONFLICT) {
            TaskCode code = decision.state() == CONFLICT ? BINDING_CONFLICT : switch (decision.reason()) {
                case "MISSING_CONFIG" -> MISSING_CONFIG;
                case "MISSING_SOURCE" -> MISSING_SOURCE;
                case "NO_ROUTE" -> NO_ROUTE;
                case "UNKNOWN_ADDRESS" -> UNKNOWN_ADDRESS;
                case "UNKNOWN_SERVICE" -> UNKNOWN_SERVICE;
                case "DIRECT_EXTERNAL" -> DIRECT_EXTERNAL;
                case "MISSING_DEPENDENCY" -> MISSING_DEPENDENCY;
                default -> UNRESOLVED_REFERENCE;
            };
            add(version.record(new ModelDiagnostic(record.id(), code, RESOLVE, 0), projected));
        }
    }

    void checkpoint() {
        checkInterrupted();
        check.run();
    }

    static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new TaskException(CANCELLED);
        }
    }
}
