package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.Basis;
import io.foliumprism.model.Fact;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.State;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Call;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.input.JavaFacts.Target;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.foliumprism.model.enums.RelationKind.CONTAINS;
import static io.foliumprism.model.enums.RelationKind.JAVA_CALL;

/**
 * 将单一模块的 Java 事实转换为可回查的图记录
 * 先登记全部声明，再按槽位引用装配调用，避免依赖文件顺序或借用其他模块的同名目标
 */
final class JavaSemantics {

    record Located(SemanticRecord record, SemanticRecord evidence) {

        String typeName() {
            Symbol symbol = (Symbol) record.fact();
            return symbol.owner().equals("<default>") ? symbol.name() : symbol.owner() + "." + symbol.name();
        }
    }

    /**
     * 只有整文件失败会扣除可用文件数，局部语法恢复或缺少槽位同样可能漏掉处理方法
     */
    record Coverage(int failures, boolean incomplete) {}

    private final Map<String, List<Located>> declarations = new HashMap<>();
    private final ModelVersion version;
    private final TaskBudget budget;
    private final Consumer<SemanticRecord> add;
    private final Runnable check;

    JavaSemantics(ModelVersion version, TaskBudget budget, Consumer<SemanticRecord> add, Runnable check) {
        this.version = version;
        this.budget = budget;
        this.add = add;
        this.check = check;
    }

    /**
     * 只统计已归属且整文件失败的源码，缺少框架制品等诊断不改变独立的语言绑定
     */
    Coverage contribute(String moduleId, List<SemanticRecord> files, Map<String, JavaFacts> inputs,
                        MvcSemantics mvc, FeignSemantics feign) {
        int failed = 0;
        boolean incomplete = false;
        for (SemanticRecord file : files) {
            check.run();
            JavaFacts facts = inputs.get(file.id());
            if (facts == null) {
                incomplete = true;
                continue;
            }
            incomplete |= facts.diagnostics().contains(TaskCode.SYNTAX_ERROR.name());
            if (facts.failed()) {
                failed++;
            }
            for (String reason : facts.diagnostics()) {
                add.accept(version.record(new ModelDiagnostic(file.id(), TaskCode.valueOf(reason), TaskStage.PARSE, 0)));
            }
            List<Located> symbols = new ArrayList<>();
            for (Declaration declaration : facts.declarations()) {
                check.run();
                Symbol symbol = declaration.symbol(moduleId, file.id(), symbols.size());
                symbols.add(locate(symbol, "declaration", declaration.location()));
            }
            declarations.put(file.id(), symbols);
            if (!facts.annotations().isEmpty()) {
                annotations(symbols, facts.annotations(), mvc, feign);
            }
        }
        for (SemanticRecord file : files) {
            check.run();
            JavaFacts facts = inputs.get(file.id());
            if (facts != null) {
                for (Call call : facts.calls()) {
                    check.run();
                    addCall(file.id(), call);
                }
            }
        }
        return new Coverage(failed, incomplete);
    }

    /**
     * 两类框架注解可出现在同一文件，按声明分组一次，具体方法归属由对应的类型决定
     */
    private void annotations(List<Located> symbols, List<Annotation> annotations, MvcSemantics mvc, FeignSemantics feign) {
        Map<Integer, List<Annotation>> grouped = new HashMap<>();
        boolean client = false;
        boolean controller = false;
        for (Annotation annotation : annotations) {
            check.run();
            switch (annotation.name()) {
                case "FeignClient" -> client = true;
                case "Controller", "RestController" -> controller = true;
            }
            grouped.computeIfAbsent(annotation.declaration(), ignored -> new ArrayList<>()).add(annotation);
        }
        if (controller) {
            mvc.contribute(symbols, grouped);
        }
        if (client) {
            feign.contribute(symbols, grouped);
        }
    }

    private Located locate(Fact fact, String role, Location location) {
        SemanticRecord evidence = version.record(location.evidence(fact.id(version.workspace()), role, 0));
        add.accept(evidence);
        SemanticRecord record = version.record(fact, Basis.direct(evidence));
        add.accept(record);
        return new Located(record, evidence);
    }

    private Located declaration(String file, int index) {
        List<Located> symbols = declarations.get(file);
        if (symbols == null || index < 0 || index >= symbols.size()) {
            throw new IllegalArgumentException("Java 引用超出本模块的声明范围");
        }
        return symbols.get(index);
    }

    private void addCall(String file, Call call) {
        if (!budget.fits(ResourceLimit.OPTIONS, 0, call.targets().size())) {
            throw new TaskException(TaskCode.RESOURCE_LIMIT);
        }
        Located caller = declaration(file, call.caller());
        Occurrence.Reference reference = new Occurrence.Reference(call.receiver(), call.name(), call.arguments(),
                call.reason().isEmpty() ? null : call.reason());
        List<Occurrence.Step> anchor = call.anchor().stream()
                .map(step -> new Occurrence.Step(step.role(), step.index())).toList();
        Located site = locate(new Occurrence(caller.record().id(), file, anchor, call.ordinal(), reference),
                "call", call.location());
        String siteId = site.record().id();
        add.accept(version.record(Relation.structure(CONTAINS, caller.record().id(), siteId, siteId),
                Basis.direct(caller.evidence(), site.evidence())));
        bind(site, call);
    }

    /**
     * 每个选项都保留调用表达式及目标声明的证据。没有目标时仍提交判定，由图统一投影边和未解诊断
     */
    private void bind(Located site, Call call) {
        List<Option> options = new ArrayList<>();
        List<SemanticRecord> inputs = new ArrayList<>();
        List<SemanticRecord> sources = new ArrayList<>();
        inputs.add(site.record());
        sources.add(site.evidence());
        boolean verified = call.reason().isEmpty();
        String reason = verified ? "SIGNATURE" : call.reason();
        for (Target target : call.targets()) {
            check.run();
            Located method = declaration(target.file(), target.declaration());
            inputs.add(method.record());
            sources.add(method.evidence());
            options.add(new Option(method.record().id(), verified ? Verdict.ACCEPT : Verdict.POSSIBLE,
                    List.of(reason), List.of(site.evidence().id(), method.evidence().id())));
        }
        Decision decision = Decision.resolve(site.record().id(), JAVA_CALL, List.of("direct", List.of(0, 0)),
                verified, "BINDING_CONFLICT".equals(reason), reason, options, budget);
        SemanticRecord binding = version.record(decision, Basis.derive("java.call", "1", sources, inputs));
        add.accept(binding);
        if (decision.state() == State.CANDIDATE) {
            TaskCode code = "MISSING_DEPENDENCY".equals(reason)
                    ? TaskCode.MISSING_DEPENDENCY : TaskCode.UNRESOLVED_REFERENCE;
            add.accept(version.record(new ModelDiagnostic(binding.id(), code, TaskStage.RESOLVE, 0),
                    Basis.derive("java.candidate", "1", List.of(), List.of(binding))));
        }
    }
}
