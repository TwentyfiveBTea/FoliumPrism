package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.model.Basis;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.MvcMapping;
import io.foliumprism.model.entity.MvcMapping.Input;
import io.foliumprism.model.entity.MvcMapping.Route;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.project.JavaSemantics.Located;
import io.foliumprism.workspace.project.MappingEvidence.Mapping;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;
import static io.foliumprism.model.enums.RelationKind.HANDLED_BY;

/**
 * 从同一服务内已复核的直接注解建立静态处理声明。证据按 Java 符号共享，
 * 展开项沿依据回查注解、导入和常量，不把语法识别提升为 Spring 类型绑定
 */
record MvcSemantics(String serviceId, TaskBudget budget, Runnable check, Consumer<SemanticRecord> add,
                    List<SemanticRecord> endpoints) {

    private record Controller(Input type, List<SemanticRecord> prefixes) {}

    /**
     * 每个文件单独按声明顺序归属方法，避免同名类型跨文件借用控制器
     */
    void contribute(List<Located> symbols, Map<Integer, List<Annotation>> byDeclaration) {
        Map<String, List<Controller>> controllers = new HashMap<>();
        for (int index = 0; index < symbols.size(); index++) {
            check.run();
            Located located = symbols.get(index);
            Symbol symbol = (Symbol) located.record().fact();
            List<Annotation> items = byDeclaration.getOrDefault(index, List.of());
            if (symbol.kind() == SymbolKind.TYPE) {
                String name = located.typeName();
                controllers.put(name, controllers(located, items));
            } else if (symbol.kind() == SymbolKind.METHOD && !items.isEmpty()) {
                List<Controller> parents = controllers.getOrDefault(symbol.owner(), List.of());
                if (!parents.isEmpty()) {
                    methods(located, items, parents);
                }
            }
        }
    }

    /**
     * 控制器按前缀而非处理方法展开，无映射方法的类型也保留独立声明
     */
    private List<Controller> controllers(Located type, List<Annotation> items) {
        int stereotype = -1;
        for (int i = 0; i < items.size(); i++) {
            String name = items.get(i).name();
            if (name.equals("RestController") || name.equals("Controller")) {
                stereotype = i;
                break;
            }
        }
        if (stereotype < 0) {
            return List.of();
        }
        List<SemanticRecord> sources = new ArrayList<>();
        List<Mapping> mappings = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Mapping mapping = new MappingEvidence(check, add).locate(type.record(), items.get(i));
            if (items.get(i).name().equals("RequestMapping") || items.get(i).name().equals("UNRESOLVED_MAPPING")) {
                mappings.add(mapping);
            } else {
                sources.addAll(mapping.common());
            }
        }
        if (mappings.isEmpty()) {
            mappings.add(new Mapping(null, List.of(), List.of()));
        }
        List<Controller> controllers = new ArrayList<>();
        int ordinal = 0;
        for (Mapping mapping : mappings) {
            List<SemanticRecord> prefixes = new ArrayList<>();
            for (String prefix : MvcMapping.prefixes(mapping.input())) {
                check.run();
                List<SemanticRecord> evidence = new ArrayList<>(sources);
                evidence.addAll(mapping.evidence(prefixes.size()));
                Basis basis = Basis.derive("mvc.syntax.controller", "1", evidence, List.of(type.record()));
                Entity entity = Entity.controller(type.record().id(), List.of(items.get(stereotype).ordinal(), ordinal++), serviceId,
                        items.get(stereotype).name(), prefix);
                SemanticRecord controller = type.record().version().record(entity, basis);
                add.accept(controller);
                prefixes.add(controller);
            }
            controllers.add(new Controller(mapping.input(), prefixes));
        }
        return controllers;
    }

    private void methods(Located method, List<Annotation> items, List<Controller> parents) {
        for (int index = 0; index < items.size(); index++) {
            Mapping mapping = new MappingEvidence(check, add).locate(method.record(), items.get(index));
            int annotation = items.get(index).ordinal();
            int start = endpoints.size();
            for (Controller parent : parents) {
                MvcMapping.forEach(parent.type(), mapping.input(), budget, check, route -> {
                    SemanticRecord controller = parent.prefixes().get(route.prefixIndex());
                    List<Integer> slot = List.of(annotation, endpoints.size() - start);
                    String ambiguity = parents.size() > 1 ? parent.type().evidenceId()
                            : items.size() > 1 ? mapping.input().evidenceId() : null;
                    endpoint(method, mapping, controller, slot, route, ambiguity);
                });
            }
        }
    }

    private void endpoint(Located method, Mapping mapping, SemanticRecord controller, List<Integer> slot,
                          Route route, String ambiguity) {
        List<Condition> conditions = route.conditions();
        if (ambiguity != null) {
            conditions = new ArrayList<>(conditions);
            conditions.add(new Condition("MAPPING", "MULTIPLE", null, false, ambiguity));
        }
        Entity entity = Entity.endpoint(method.record().id(), slot, controller.id(), serviceId, route.methods(),
                route.pathParts(), conditions);
        Basis basis = Basis.derive("mvc.syntax.endpoint", "1", mapping.evidence(route.pathIndex()),
                List.of(controller, method.record()));
        SemanticRecord endpoint = method.record().version().record(entity, basis);
        add.accept(endpoint);
        endpoints.add(endpoint);
        Relation handler = Relation.structure(HANDLED_BY, endpoint.id(), entity.ownerId(), endpoint.id());
        add.accept(endpoint.version().record(handler,
                Basis.derive("mvc.handler", "1", List.of(method.evidence()), List.of(endpoint))));
        if (entity.uncertain()) {
            TaskCode code = conditions.stream().anyMatch(item -> item.operator().equals("ALIAS_CONFLICT"))
                    ? TaskCode.BINDING_CONFLICT : TaskCode.UNRESOLVED_REFERENCE;
            add.accept(endpoint.version().record(new ModelDiagnostic(endpoint.id(), code, RESOLVE, 0),
                    Basis.derive("mvc.uncertain", "1", List.of(), List.of(endpoint))));
        }
    }
}
