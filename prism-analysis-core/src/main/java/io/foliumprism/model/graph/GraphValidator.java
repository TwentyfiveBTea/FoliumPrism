package io.foliumprism.model.graph;

import io.foliumprism.model.Basis;
import io.foliumprism.model.Basis.Dependency;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.Fact;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.entity.enums.MethodMode;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.workspace.enums.ProjectionState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.model.entity.enums.EntityKind.*;
import static io.foliumprism.model.enums.Dimension.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.RESOLVED;
import static io.foliumprism.resolution.enums.Verdict.EXCLUDE;
import static io.foliumprism.workspace.enums.FingerprintKind.*;

/**
 * 在完整的输入集合上校验归属、证据和判定，先收集后检查，允许前向引用
 */
final class GraphValidator {

    private final Map<String, SemanticRecord> records;
    private final Runnable check;
    private final Map<String, String> bindings = new HashMap<>();
    private final Set<String> contained = new HashSet<>();
    private final Map<String, List<String>> dependencies = new HashMap<>();
    private final Map<String, List<String>> overrides = new HashMap<>();

    GraphValidator(Map<String, SemanticRecord> records, Runnable check) {
        this.records = records;
        this.check = check;
    }

    void validate() {
        int workspaces = 0;
        int occurrences = 0;
        for (SemanticRecord record : records.values()) {
            check.run();
            validateBasis(record);
            switch (record.fact()) {
                case Workspace ignored -> workspaces++;
                case Repository ignored -> { }
                case SourceModule module -> require(module.repositoryId(), Repository.class);
                case Service service -> {
                    require(service.repositoryId(), Repository.class);
                    for (String moduleId : service.moduleIds()) {
                        expect(require(moduleId, SourceModule.class).repositoryId().equals(service.repositoryId()));
                    }
                }
                case SourceFile file -> expect(require(file.moduleId(), SourceModule.class).repositoryId()
                        .equals(file.repositoryId()));
                case Configuration config -> configuration(record, config);
                case Symbol symbol -> {
                    SourceFile file = require(symbol.fileId(), SourceFile.class);
                    expect(file.moduleId().equals(symbol.moduleId()) && file.fingerprint().kind() == RAW);
                }
                case Occurrence occurrence -> {
                    Symbol caller = require(occurrence.callerId(), Symbol.class);
                    expect((caller.kind() == SymbolKind.METHOD || caller.kind() == SymbolKind.CONSTRUCTOR)
                            && caller.fileId().equals(occurrence.fileId()));
                    occurrences++;
                }
                case Entity entity -> entity(entity);
                case SourceEvidence evidence -> evidence(evidence);
                case Relation relation -> structure(record, relation);
                case Decision decision -> decision(record, decision);
                case ModelDiagnostic diagnostic -> lookup(diagnostic.subjectId());
                default -> throw new IllegalArgumentException("未知语义记录类型");
            }
        }
        expect(workspaces == 1 && occurrences == contained.size());
        rejectCycles(dependencies);
        rejectCycles(overrides);
    }

    private void configuration(SemanticRecord record, Configuration config) {
        Service service = require(config.serviceId(), Service.class);
        if (config.fileId() == null) {
            Repository repo = require(service.repositoryId(), Repository.class);
            expect(repo.repoKey().equals(config.bindingRepoKey()) && service.names().contains(config.publicValue()));
            expect(record.basis().evidence().stream().map(id -> require(id, SourceEvidence.class))
                    .anyMatch(source -> source.origin() == EvidenceOrigin.MANUAL
                            && config.bindingRepoKey().equals(source.location().get("repo_key"))
                            && config.publicValue().equals(source.location().get("service_name"))));
        } else {
            SourceFile file = require(config.fileId(), SourceFile.class);
            expect(file.fingerprint().kind() != RAW && service.moduleIds().contains(file.moduleId()));
            expect(config.state() != ProjectionState.KNOWN || file.fingerprint().kind() == PROJECTION);
        }
        for (String other : config.overriddenIds()) {
            expect(require(other, Configuration.class).serviceId().equals(config.serviceId()));
            overrides.computeIfAbsent(other, ignored -> new ArrayList<>()).add(record.id());
        }
    }

    private void entity(Entity entity) {
        Symbol owner = require(entity.ownerId(), Symbol.class);
        for (Condition condition : entity.conditions()) {
            require(condition.evidenceId(), SourceEvidence.class);
        }
        for (String config : entity.configIds()) {
            require(config, Configuration.class);
        }
        if (entity.serviceId() != null) {
            expect(require(entity.serviceId(), Service.class).moduleIds().contains(owner.moduleId()));
        }
        switch (entity.kind()) {
            case CONTROLLER, FEIGN_CLIENT -> expect(owner.kind() == SymbolKind.TYPE);
            case FEIGN_REQUEST, HTTP_ENDPOINT -> {
                Entity parent = entity.kind() == FEIGN_REQUEST ? entity(entity.clientId(), FEIGN_CLIENT)
                        : entity(entity.controllerId(), CONTROLLER);
                Symbol declaration = require(parent.ownerId(), Symbol.class);
                expect(owner.kind() == SymbolKind.METHOD && declaration.fileId().equals(owner.fileId())
                        && declaration.moduleId().equals(owner.moduleId())
                        && owner.owner().equals(declaration.owner() + "." + declaration.name()));
                if (entity.kind() == HTTP_ENDPOINT) {
                    expect(parent.serviceId().equals(entity.serviceId()));
                }
            }
        }
    }

    private Entity entity(String id, EntityKind kind) {
        Entity item = require(id, Entity.class);
        expect(item.kind() == kind);
        return item;
    }

    private void evidence(SourceEvidence evidence) {
        Fact owner = lookup(evidence.ownerId()).fact();
        expect(!(owner instanceof SourceEvidence));
        if (evidence.origin() == EvidenceOrigin.MANUAL) {
            String name = (String) evidence.location().get("service_name");
            Repository repo = switch (owner) {
                case Repository repository -> repository;
                case Service service -> {
                    expect(service.names().contains(name));
                    yield require(service.repositoryId(), Repository.class);
                }
                default -> throw new IllegalArgumentException("人工服务选择必须属于对应仓库或服务");
            };
            expect(repo.repoKey().equals(evidence.location().get("repo_key")));
            String prior = bindings.putIfAbsent(repo.repoKey(), name);
            expect(prior == null || name.equals(prior));
            return;
        }
        SourceFile file = require(evidence.fileId(), SourceFile.class);
        expect(evidence.fingerprint().equals(file.fingerprint().digest())
                && file.fingerprint().kind() == (evidence.origin() == EvidenceOrigin.CONFIG ? PROJECTION : RAW));
        String ownerFile = switch (owner) {
            case SourceFile ignored -> evidence.ownerId();
            case Configuration config -> {
                expect(config.fileId() != null);
                yield config.fileId();
            }
            case Occurrence occurrence -> occurrence.fileId();
            case Symbol symbol -> symbol.fileId();
            case Entity entity -> require(entity.ownerId(), Symbol.class).fileId();
            default -> null;
        };
        expect(ownerFile == null || ownerFile.equals(evidence.fileId()));
    }

    private void structure(SemanticRecord record, Relation edge) {
        Set<String> evidence = Set.copyOf(record.basis().evidence());
        expect(!evidence.isEmpty());
        for (Condition condition : edge.conditions()) {
            check.run();
            expect(evidence.contains(condition.evidenceId()));
        }
        String from = edge.fromId();
        String to = edge.toId();
        expect(evidence.stream().map(id -> require(id, SourceEvidence.class).ownerId())
                .anyMatch(id -> id.equals(from) || id.equals(to) || id.equals(record.id())));
        switch (edge.kind()) {
            case CONTAINS -> expect(require(to, Occurrence.class).callerId().equals(from)
                    && edge.siteId().equals(to) && contained.add(to));
            case DECLARES_REQUEST -> expect(entity(to, FEIGN_REQUEST).ownerId().equals(from) && edge.siteId().equals(to));
            case HANDLED_BY -> expect(entity(from, HTTP_ENDPOINT).ownerId().equals(to) && edge.siteId().equals(from));
            case CONFIGURES -> {
                Configuration config = require(from, Configuration.class);
                expect(edge.siteId().equals(from)
                        && (to.equals(config.serviceId()) || lookup(to).fact() instanceof Entity));
            }
            default -> throw new IllegalArgumentException("不能直接写入判定边");
        }
    }

    /**
     * 选项比较的原料由上游提供，这里独立核对主体、选项与依据的闭合性
     * 不能依靠无关证据或已知的目标服务，证明一个具体方法或端点就是匹配结果
     */
    private void decision(SemanticRecord record, Decision decision) {
        Basis basis = record.basis();
        expect(!basis.rules().isEmpty());
        String subject = decision.subjectId();
        Set<String> evidence = Set.copyOf(basis.evidence());
        Set<String> owners = new HashSet<>();
        for (String id : evidence) {
            owners.add(require(id, SourceEvidence.class).ownerId());
        }
        Set<String> inputs = new HashSet<>();
        for (Dependency dependency : basis.dependencies()) {
            if (dependency.dimension() == SEMANTIC) {
                inputs.add(dependency.id());
            }
        }
        expect(inputs.contains(subject));
        Set<String> services = Set.of();
        switch (decision.predicate()) {
            case JAVA_CALL -> {
                Occurrence call = require(subject, Occurrence.class);
                expect(owners.contains(subject));
                expect(decision.state() != RESOLVED || call.reference().unknownReason() == null);
            }
            case TARGET_SERVICE -> {
                Entity request = entity(subject, FEIGN_REQUEST);
                expect(owners.contains(request.clientId()) || owners.contains(subject));
            }
            case HTTP_MATCH -> {
                Entity request = entity(subject, FEIGN_REQUEST);
                expect(owners.contains(subject) || owners.contains(request.ownerId()));
                expect(decision.state() != RESOLVED || known(request));
                services = targetServices(decision, basis);
            }
            default -> throw new IllegalArgumentException("结构关系无需候选判定");
        }
        for (Option option : decision.options()) {
            check.run();
            expect(inputs.contains(option.targetId()) && evidence.containsAll(option.sourceEvidenceIds()));
            validateOption(decision, option, services);
        }
    }

    private void validateOption(Decision decision, Option option, Set<String> services) {
        String target = option.targetId();
        String subject = decision.subjectId();
        boolean reachable = option.verdict() != EXCLUDE;
        Set<String> owners = new HashSet<>();
        for (String source : option.sourceEvidenceIds()) {
            owners.add(require(source, SourceEvidence.class).ownerId());
        }
        switch (decision.predicate()) {
            case JAVA_CALL -> {
                Symbol method = require(target, Symbol.class);
                Occurrence call = require(subject, Occurrence.class);
                Symbol caller = require(call.callerId(), Symbol.class);
                expect((method.kind() == SymbolKind.METHOD || method.kind() == SymbolKind.CONSTRUCTOR)
                        && owners.contains(target));
                if (reachable) {
                    expect(caller.moduleId().equals(method.moduleId()));
                    expect(decision.state() != RESOLVED || method.binding() == Binding.VERIFIED
                            && call.reference().name().equals(method.name()));
                }
            }
            case TARGET_SERVICE -> {
                require(target, Service.class);
                Entity request = entity(subject, FEIGN_REQUEST);
                expect(!reachable || entity(request.clientId(), FEIGN_CLIENT).addressKind() == AddressKind.SERVICE);
                expect(!reachable || owners.stream().anyMatch(owner -> owner.equals(target)
                        || lookup(owner).fact() instanceof Configuration config && config.serviceId().equals(target)));
            }
            case HTTP_MATCH -> {
                Entity endpoint = entity(target, HTTP_ENDPOINT);
                expect(owners.contains(target) || owners.contains(endpoint.ownerId()));
                if (reachable) {
                    expect(services.contains(endpoint.serviceId()));
                    expect(decision.state() != RESOLVED || known(endpoint));
                }
            }
            default -> throw new IllegalArgumentException("选项没有对应谓词");
        }
    }

    private static boolean known(Entity entity) {
        return entity.methods().mode() != MethodMode.UNKNOWN && entity.conditions().stream().allMatch(Condition::known);
    }

    /**
     * 请求只能关联同一主体的服务判断所允许的目标，服务未确定时不提升下游结论
     */
    private Set<String> targetServices(Decision http, Basis basis) {
        Set<String> targets = new HashSet<>();
        boolean found = false;
        for (Dependency dependency : basis.dependencies()) {
            if (dependency.dimension() == BASIS && lookup(dependency.id()).fact() instanceof Decision service
                    && service.predicate() == TARGET_SERVICE && service.subjectId().equals(http.subjectId())) {
                expect(!found && (http.state() != RESOLVED || service.state() == RESOLVED));
                found = true;
                for (Option option : service.options()) {
                    if (option.verdict() != EXCLUDE) {
                        targets.add(option.targetId());
                    }
                }
            }
        }
        expect(found);
        return targets;
    }

    private void validateBasis(SemanticRecord record) {
        Basis basis = record.basis();
        if (record.fact() instanceof SourceEvidence) {
            expect(basis.equals(Basis.empty()));
        }
        for (String source : basis.evidence()) {
            require(source, SourceEvidence.class);
        }
        boolean grounded = !basis.evidence().isEmpty();
        for (Dependency dependency : basis.dependencies()) {
            check.run();
            SemanticRecord target = lookup(dependency.id());
            if (!dependency.dimension().hash(target.revision()).equals(dependency.hash())) {
                throw new IllegalArgumentException("推导依赖与当前修订不符");
            }
            if (dependency.dimension() == BASIS) {
                dependencies.computeIfAbsent(target.id(), ignored -> new ArrayList<>()).add(record.id());
                grounded |= !target.basis().evidence().isEmpty() || !target.basis().rules().isEmpty();
            }
        }
        expect(basis.rules().isEmpty() || grounded);
    }

    /**
     * 只对依据和配置覆盖分别做拓扑校验，普通调用关系可以有环，长链不占用递归栈
     */
    private void rejectCycles(Map<String, List<String>> users) {
        Map<String, Integer> degrees = new HashMap<>();
        users.forEach((source, targets) -> {
            check.run();
            degrees.putIfAbsent(source, 0);
            for (String target : targets) {
                degrees.merge(target, 1, Integer::sum);
            }
        });
        ArrayDeque<String> ready = new ArrayDeque<>();
        degrees.forEach((id, count) -> {
            if (count == 0) {
                ready.add(id);
            }
        });
        int processed = 0;
        while (!ready.isEmpty()) {
            check.run();
            processed++;
            for (String target : users.getOrDefault(ready.remove(), List.of())) {
                if (degrees.merge(target, -1, Integer::sum) == 0) {
                    ready.add(target);
                }
            }
        }
        if (processed != degrees.size()) {
            throw new IllegalArgumentException("推导依据或配置覆盖存在环");
        }
    }

    private SemanticRecord lookup(String id) {
        SemanticRecord record = records.get(id);
        if (record == null) {
            throw new IllegalArgumentException("语义记录引用缺失");
        }
        return record;
    }

    private <T> T require(String id, Class<T> type) {
        Fact fact = lookup(id).fact();
        expect(type.isInstance(fact));
        return type.cast(fact);
    }

    private static void expect(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("语义记录的归属、证据或判定不一致");
        }
    }
}
