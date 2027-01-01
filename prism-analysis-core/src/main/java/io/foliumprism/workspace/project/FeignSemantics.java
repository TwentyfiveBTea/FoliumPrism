package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.model.Basis;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.MvcMapping;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.entity.enums.MethodMode;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Attribute;
import io.foliumprism.workspace.policy.DisclosurePolicy;
import io.foliumprism.workspace.project.JavaSemantics.Located;
import io.foliumprism.workspace.project.MappingEvidence.Mapping;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;
import static io.foliumprism.model.enums.RelationKind.DECLARES_REQUEST;

/**
 * 仅按当前文件直接声明的客户端接口和方法映射建立请求，调用与目标匹配各自独立
 */
record FeignSemantics(String serviceId, TaskBudget budget, Runnable check, Consumer<SemanticRecord> add,
                      List<Request> requests) {

    record Request(String serviceId, SemanticRecord client, SemanticRecord record) {}

    private record Client(SemanticRecord record, MvcMapping.Input prefix, boolean uncertain) {}

    /**
     * 按声明顺序更新当前文件中的类型，防止嵌套类型或同名声明借用其他客户端的方法映射
     */
    void contribute(List<Located> symbols, Map<Integer, List<Annotation>> byDeclaration) {
        Map<String, Client> clients = new HashMap<>();
        for (int index = 0; index < symbols.size(); index++) {
            check.run();
            Located located = symbols.get(index);
            Symbol symbol = (Symbol) located.record().fact();
            List<Annotation> items = byDeclaration.getOrDefault(index, List.of());
            if (symbol.kind() == SymbolKind.TYPE) {
                String name = located.typeName();
                clients.remove(name);
                for (Annotation annotation : items) {
                    if (annotation.name().equals("FeignClient")) {
                        Client client = client(located.record(), annotation);
                        if (items.size() == 1) {
                            clients.put(name, client);
                        } else {
                            diagnostic(client.record(), TaskCode.UNRESOLVED_REFERENCE);
                        }
                    }
                }
            } else if (symbol.kind() == SymbolKind.METHOD) {
                Client client = clients.get(symbol.owner());
                if (client != null) {
                    for (Annotation annotation : items) {
                        requests(located, annotation, client, items.size() > 1);
                    }
                }
            }
        }
    }

    /**
     * 仅使用宿主复核后的属性。两个别名同时出现时必须能证明同值，未知值不能被另一侧替代
     * 显式地址按受限标记和空值区分，任何未确认的地址都不能回退到服务名
     */
    private Client client(SemanticRecord type, Annotation annotation) {
        Map<String, Attribute> fields = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (Attribute item : annotation.attributes()) {
            check.run();
            if (fields.put(item.key(), item) != null) {
                duplicates.add(item.key());
            }
        }
        Attribute first = fields.get("name");
        Attribute other = fields.get("value");
        Attribute selected = first == null ? other : first;
        String name = selected == null ? null : selected.value();
        boolean conflict = !duplicates.isEmpty();
        if (first != null && other != null && (name == null || !name.equals(other.value()))) {
            conflict |= name != null && other.value() != null;
            name = null;
        }
        if (duplicates.contains("name") || duplicates.contains("value") || name == null || name.isEmpty()) {
            name = Entity.UNKNOWN_REFERENCE;
        }
        String context = fields.containsKey("contextId") ? fields.get("contextId").value() : "";
        boolean unknownContext = context == null || !context.isEmpty() && !Service.validName(context);
        if (unknownContext || context.isEmpty() || duplicates.contains("contextId")) {
            context = type.id();
        }
        String prefix = fields.containsKey("path") ? fields.get("path").value() : "";
        if (prefix == null || duplicates.contains("path") || DisclosurePolicy.restrictedMapping("path", prefix)
                || !Entity.permittedPath(prefix)) {
            prefix = "";
        }
        Attribute url = fields.get("url");
        AddressKind address = AddressKind.SERVICE;
        if (duplicates.contains("url")) {
            address = AddressKind.UNKNOWN;
        } else if (url != null && !"".equals(url.value())) {
            address = url.restricted() ? AddressKind.DIRECT : AddressKind.UNKNOWN;
        }
        ModelVersion version = type.version();
        Entity entity = Entity.client(type.id(), List.of(annotation.ordinal(), 0), name,
                address, context, prefix, List.of());
        Mapping mapping = new MappingEvidence(check, add).locate(version, entity.id(version.workspace()), annotation);
        SemanticRecord client = version.record(entity,
                Basis.derive("feign.syntax.client", "1", mapping.common(), List.of(type)));
        add.accept(client);
        if (conflict || unknownContext) {
            diagnostic(client, conflict ? TaskCode.BINDING_CONFLICT : TaskCode.UNRESOLVED_REFERENCE);
        }
        return new Client(client, mapping.input(), conflict || unknownContext);
    }

    /**
     * 默认 SpringMvcContract 在省略请求方法时使用 GET。无法求值的显式方法仍为未知
     * 多项声明保留原槽位和取值，不能证明契约有效时以未知条件阻止唯一匹配
     */
    private void requests(Located method, Annotation annotation, Client client, boolean repeated) {
        Mapping mapping = new MappingEvidence(check, add).locate(method.record(), annotation);
        ModelVersion version = method.record().version();
        boolean multiple = repeated || mapping.paths().size() > 1 || mapping.input().attributes().stream()
                .filter(item -> item.key().equals("method")).count() > 1;
        MvcMapping.forEach(client.prefix(), mapping.input(), budget, check, route -> {
            List<Condition> conditions = new ArrayList<>(route.conditions());
            if (multiple) {
                conditions.add(new Condition("MAPPING", "MULTIPLE", null, false, mapping.input().evidenceId()));
            }
            if (client.uncertain()) {
                conditions.add(new Condition("CLIENT", "UNKNOWN", null, false, client.prefix().evidenceId()));
            }
            boolean implicit = route.methods().mode() == MethodMode.ANY;
            HttpMethods methods = implicit ? HttpMethods.of("GET") : route.methods();
            List<Integer> slot = List.of(annotation.ordinal(), route.pathIndex());
            Entity request = Entity.request(method.record().id(), slot, client.record().id(),
                    ((Entity) client.record().fact()).nameRef(), methods, route.pathParts(), conditions);
            String rule = implicit ? "feign.default.get" : "feign.syntax.request";
            SemanticRecord record = version.record(request, Basis.derive(rule, "1",
                    mapping.evidence(route.pathIndex()), List.of(client.record(), method.record())));
            add.accept(record);
            requests.add(new Request(serviceId, client.record(), record));
            Relation declaration = Relation.structure(DECLARES_REQUEST, request.ownerId(), record.id(), record.id());
            add.accept(version.record(declaration, Basis.derive("feign.declaration", "1",
                    List.of(method.evidence()), List.of(record))));
            if (request.uncertain()) {
                boolean conflict = conditions.stream().anyMatch(item -> item.operator().equals("ALIAS_CONFLICT"));
                diagnostic(record, conflict ? TaskCode.BINDING_CONFLICT : TaskCode.UNRESOLVED_REFERENCE);
            }
        });
    }

    private void diagnostic(SemanticRecord subject, TaskCode code) {
        add.accept(subject.version().record(new ModelDiagnostic(subject.id(), code, RESOLVE, 0),
                Basis.derive("feign.uncertain", "1", List.of(), List.of(subject))));
    }
}
