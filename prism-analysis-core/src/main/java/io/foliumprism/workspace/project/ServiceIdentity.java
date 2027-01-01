package io.foliumprism.workspace.project;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.*;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.workspace.enums.ConfigCoverage;
import io.foliumprism.workspace.input.FileFingerprint;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.TaskCode.BINDING_CONFLICT;
import static io.foliumprism.api.task.enums.TaskCode.MISSING_CONFIG;
import static io.foliumprism.api.task.enums.TaskCode.UNKNOWN_SERVICE;
import static io.foliumprism.api.task.enums.TaskStage.PARSE;
import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;
import static io.foliumprism.model.enums.Dimension.LOCATION;
import static io.foliumprism.model.enums.RelationKind.CONFIGURES;
import static io.foliumprism.workspace.enums.FingerprintKind.RAW;
import static io.foliumprism.workspace.enums.FingerprintKind.UNAVAILABLE;
import static io.foliumprism.workspace.enums.ProjectionState.CONFLICT;
import static io.foliumprism.workspace.enums.ProjectionState.KNOWN;

/**
 * 按唯一生产模块建立仓内服务。模块键决定稳定身份，服务名称只参与当前环境的语义修订
 */
final class ServiceIdentity {

    private ServiceIdentity() {}

    /**
     * 只用完整、无冲突的投影推定自动名称。人工绑定优先，覆盖时仍保留各配置及直接证据
     * 调用方按仓传入同一版本的配置文件，逐条接收贡献并检查预算和取消
     *
     * @return 本仓稳定服务标识，缺少服务名时仍可用于归属控制器
     */
    static String contribute(ModelVersion version, SemanticRecord repository, SemanticRecord module,
                             String environment, String binding, ConfigCoverage coverage, List<SemanticRecord> configs,
                             Consumer<SemanticRecord> add) {
        if (!version.equals(repository.version()) || !version.equals(module.version())
                || !(repository.fact() instanceof Repository repo) || !(module.fact() instanceof SourceModule source)
                || !source.repositoryId().equals(repository.id())) {
            throw new IllegalArgumentException("服务模块不属于当前仓库或输入版本");
        }
        Service unnamed = new Service(repository.id(), source.moduleKey(), List.of(module.id()), List.of(), environment);
        String id = unnamed.id(version.workspace());
        List<SemanticRecord> inputs = new ArrayList<>();
        List<Basis.Dependency> missing = new ArrayList<>();
        String automatic = null;
        boolean conflict = false;
        boolean incomplete = coverage != ConfigCoverage.COMPLETE;
        if (coverage == ConfigCoverage.MISSING) {
            add.accept(version.record(new ModelDiagnostic(id, MISSING_CONFIG, RESOLVE, 0)));
        }
        for (SemanticRecord record : configs) {
            if (!version.equals(record.version()) || !(record.fact() instanceof SourceFile file)
                    || !repository.id().equals(file.repositoryId()) || !module.id().equals(file.moduleId())
                    || file.fingerprint().kind() == RAW) {
                throw new IllegalArgumentException("服务配置不属于当前模块或输入版本");
            }
            FileFingerprint fingerprint = file.fingerprint();
            if (fingerprint.fields().isEmpty()) {
                // 空投影与无法投影均没有可定位的字段，直接引用文件的投影状态，不伪造配置或坐标
                missing.add(new Basis.Dependency(record, LOCATION));
                if (fingerprint.kind() == UNAVAILABLE) {
                    incomplete = true;
                    ModelDiagnostic diagnostic = fingerprint.issue() == null
                            ? new ModelDiagnostic(record.id(), MISSING_CONFIG, RESOLVE, 0)
                            : new ModelDiagnostic(record.id(), fingerprint.issue().code(), PARSE, 0);
                    add.accept(version.record(diagnostic));
                }
                continue;
            }
            // 同文件重复键即使字面值一致也不可消歧，不同文件则允许同级同值
            conflict |= fingerprint.fields().size() > 1;
            for (FileFingerprint.Field field : fingerprint.fields()) {
                if (field.state() == KNOWN) {
                    conflict |= automatic != null && !automatic.equals(field.publicValue());
                    automatic = field.publicValue();
                } else {
                    conflict |= field.state() == CONFLICT;
                    incomplete = true;
                }
                Configuration config = new Configuration(id, record.id(), field.ordinal(), field.state(),
                        field.publicValue(), List.of());
                // 每条配置记录各自拥有一份名称证据，字段在文件中的顺序只用于定位
                SourceEvidence evidence = EvidenceSource.projected(record.id(), fingerprint, field.ordinal(),
                        config.id(version.workspace()), "name", 0);
                SemanticRecord declaration = configure(version, config, evidence, add);
                inputs.add(declaration);
                if (fingerprint.issue() != null && field.state() != CONFLICT) {
                    add.accept(version.record(new ModelDiagnostic(declaration.id(), fingerprint.issue().code(), PARSE, 0)));
                }
            }
        }
        if (conflict) {
            add.accept(version.record(new ModelDiagnostic(id, BINDING_CONFLICT, RESOLVE, 0)));
        }
        String name = binding;
        if (binding != null) {
            String revision = CanonicalJson.hash(List.of(repo.repoKey(), binding));
            SourceEvidence evidence = SourceEvidence.manual(id, "binding", 0, repo.repoKey(), binding, revision);
            Configuration selected = new Configuration(id, null, 0, KNOWN, binding,
                    inputs.stream().map(SemanticRecord::id).toList(), repo.repoKey());
            inputs.add(configure(version, selected, evidence, add));
        } else if (!incomplete && !conflict) {
            name = automatic;
        }
        Service service = name == null ? unnamed
                : new Service(repository.id(), source.moduleKey(), List.of(module.id()), List.of(name), environment);
        Basis basis = inputs.isEmpty() ? Basis.empty() : Basis.derive("service.name", "1", List.of(), inputs);
        if (!missing.isEmpty()) {
            missing.addAll(basis.dependencies());
            basis = new Basis(basis.evidence(), missing, basis.rules());
        }
        add.accept(version.record(service, basis));
        if (name == null) {
            add.accept(version.record(new ModelDiagnostic(id, UNKNOWN_SERVICE, RESOLVE, 0)));
        }
        return id;
    }

    private static SemanticRecord configure(ModelVersion version, Configuration config, SourceEvidence evidence,
                                            Consumer<SemanticRecord> add) {
        SemanticRecord source = version.record(evidence);
        add.accept(source);
        Basis basis = Basis.direct(source);
        SemanticRecord record = version.record(config, basis);
        add.accept(record);
        add.accept(version.record(Relation.structure(CONFIGURES, record.id(), config.serviceId(), record.id()), basis));
        return record;
    }
}
