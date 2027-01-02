package io.foliumprism.model.graph;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.Basis.Dependency;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.Dimension;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.resolution.Decision;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

import static io.foliumprism.model.enums.Dimension.BASIS;
import static io.foliumprism.model.enums.RecordType.SOURCE_EVIDENCE;

/**
 * 已核验的单版内存图。按记录标识排序建立索引，反向索引引用同一条边
 * 仅供持有该版本完整授权的宿主使用，不做文件读取、用户可见性裁剪或隐式解析
 */
public final class SemanticGraph {

    private record Link(String id, RelationKind kind) {}

    private record Input(String id, Dimension dimension) {}

    /**
     * 包含投影关系的去重计量。字节仅指图构建阶段的规范负载
     */
    public record Usage(int records, int relations, long chargedBytes) {}

    private final Usage usage;
    private final ModelVersion version;
    private final List<ModelDiagnostic> diagnostics = new ArrayList<>();
    private final Map<String, List<SemanticRecord>> diagnosticsBySubject = new HashMap<>();
    private final Map<TaskCode, Integer> diagnosticCounts = new EnumMap<>(TaskCode.class);
    private final Map<String, SemanticRecord> records;
    private final Map<RecordType, List<SemanticRecord>> types = new EnumMap<>(RecordType.class);
    private final Map<String, List<SemanticRecord>> evidenceByOwner = new HashMap<>();
    private final Map<Link, List<Relation>> outgoing = new HashMap<>();
    private final Map<Link, List<Relation>> incoming = new HashMap<>();
    private final Map<Link, List<Decision>> decisions = new HashMap<>();
    private final Map<Input, List<SemanticRecord>> dependents = new HashMap<>();

    /**
     * 从已固定的人工事实或受信贡献构建。传入结构边与原判定，判定边由这里统一投影
     * 检查点由任务提供，负责撤权、取消和时间预算。任何一步失败都不返回半成品
     */
    public static SemanticGraph build(ModelVersion version, Iterable<SemanticRecord> inputs,
                                      TaskBudget budget, Runnable check) {
        return assemble(version, inputs::forEach, budget, check, bytes -> true);
    }

    /**
     * 同步逐条生成事实，不保留接收器，任一拒绝必须中止本次贡献
     */
    @FunctionalInterface
    public interface Contributions {

        void produce(Consumer<SemanticRecord> add);
    }

    /**
     * 在生成阶段逐条校验并预留宿主内存，避免先建立完整的未计量记录集合
     * 调用方在任务退出时统一归还预留，生成与校验期间均执行任务检查点
     */
    public static SemanticGraph assemble(ModelVersion version, Contributions inputs, TaskBudget budget,
                                         Runnable check, LongPredicate reserve) {
        GraphBuilder builder = new GraphBuilder(Objects.requireNonNull(version), budget, check, reserve);
        return new SemanticGraph(version, builder.collect(inputs), budget, builder::checkpoint, builder.usage());
    }

    private SemanticGraph(ModelVersion version, Map<String, SemanticRecord> records, TaskBudget budget,
                          Runnable check, Usage usage) {
        this.usage = usage;
        this.version = version;
        this.records = records;
        for (SemanticRecord record : records.values()) {
            check.run();
            add(types, record.fact().type(), record);
            if (record.fact() instanceof Relation edge) {
                add(outgoing, new Link(edge.fromId(), edge.kind()), edge);
                add(incoming, new Link(edge.toId(), edge.kind()), edge);
            } else if (record.fact() instanceof SourceEvidence evidence) {
                add(evidenceByOwner, evidence.ownerId(), record);
            } else if (record.fact() instanceof ModelDiagnostic diagnostic) {
                add(diagnosticsBySubject, diagnostic.subjectId(), record);
                diagnosticCounts.merge(diagnostic.code(), 1, Integer::sum);
                if (diagnostics.size() < budget.limit(ResourceLimit.DIAGNOSTICS)) {
                    diagnostics.add(diagnostic);
                }
            } else if (record.fact() instanceof Decision decision) {
                add(decisions, new Link(decision.subjectId(), decision.predicate()), decision);
            }
            for (Dependency dependency : record.basis().dependencies()) {
                add(dependents, new Input(dependency.id(), dependency.dimension()), record);
            }
        }
        check.run();
    }

    private static <K, V> void add(Map<K, List<V>> index, K key, V value) {
        index.computeIfAbsent(key, ignored -> new ArrayList<>(1)).add(value);
    }

    public Usage usage() {
        return usage;
    }

    public ModelVersion version() {
        return version;
    }

    /**
     * 按本图逻辑身份查找，不存在时返回 null
     */
    public SemanticRecord get(String id) {
        return records.get(id);
    }

    /**
     * 按类型读取已核验的记录数，避免仅为计数复制整份记录列表
     */
    public int count(RecordType type) {
        return types.getOrDefault(type, List.of()).size();
    }

    /**
     * 查询只读索引视图。建图完成后不再写入，续查无需复制整组记录
     */
    public List<SemanticRecord> records(RecordType type) {
        return Collections.unmodifiableList(types.getOrDefault(type, List.of()));
    }

    /**
     * 按任务展示额度返回稳定顺序的诊断，完整记录仍参与修订和索引
     */
    public List<ModelDiagnostic> diagnostics() {
        return Collections.unmodifiableList(diagnostics);
    }

    /**
     * 按主体查找本版全部诊断记录，受建图总记录预算约束，独立于任务诊断摘要的展示上限
     */
    public List<SemanticRecord> diagnosticsFor(String subjectId) {
        return Collections.unmodifiableList(diagnosticsBySubject.getOrDefault(subjectId, List.of()));
    }

    public Map<TaskCode, Integer> diagnosticCounts() {
        return Map.copyOf(diagnosticCounts);
    }

    /**
     * 查询在声明、调用点或其他事实本身定位的直接证据，与推导实际使用的来源分开
     */
    public List<SemanticRecord> evidenceFor(String ownerId) {
        return Collections.unmodifiableList(evidenceByOwner.getOrDefault(ownerId, List.of()));
    }

    public List<Relation> outgoing(String id, RelationKind kind) {
        return Collections.unmodifiableList(outgoing.getOrDefault(new Link(id, kind), List.of()));
    }

    public List<Relation> incoming(String id, RelationKind kind) {
        return Collections.unmodifiableList(incoming.getOrDefault(new Link(id, kind), List.of()));
    }

    /**
     * 无边时依然能获取未解引用和排除理由
     */
    public List<Decision> decisions(String subjectId, RelationKind predicate) {
        return Collections.unmodifiableList(decisions.getOrDefault(new Link(subjectId, predicate), List.of()));
    }

    /**
     * 只返回实际使用指定维度的直接依赖者，不进行增量重算
     */
    public List<SemanticRecord> dependents(String id, Dimension dimension) {
        return Collections.unmodifiableList(dependents.getOrDefault(new Input(id, dimension), List.of()));
    }

    /**
     * 沿依据维度迭代回查直接来源，共享子图只访问一次，不沿普通业务关系展开
     */
    public List<SemanticRecord> sources(String id) {
        if (!records.containsKey(id)) {
            return List.of();
        }
        Set<String> visited = new HashSet<>();
        Map<String, SemanticRecord> sources = new TreeMap<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(id);
        visited.add(id);
        while (!pending.isEmpty()) {
            GraphBuilder.checkInterrupted();
            SemanticRecord record = records.get(pending.remove());
            if (record.fact().type() == SOURCE_EVIDENCE) {
                sources.put(record.id(), record);
            }
            for (String source : record.basis().evidence()) {
                sources.put(source, records.get(source));
            }
            for (Dependency dependency : record.basis().dependencies()) {
                if (dependency.dimension() == BASIS && visited.add(dependency.id())) {
                    pending.add(dependency.id());
                }
            }
        }
        return List.copyOf(sources.values());
    }
}
