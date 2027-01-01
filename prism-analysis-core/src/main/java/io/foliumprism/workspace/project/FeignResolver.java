package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.Basis;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.ResourceLimit.OPTIONS;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.model.enums.Dimension.SEMANTIC;
import static io.foliumprism.model.enums.RelationKind.HTTP_MATCH;
import static io.foliumprism.model.enums.RelationKind.TARGET_SERVICE;
import static io.foliumprism.resolution.enums.State.RESOLVED;
import static io.foliumprism.resolution.enums.Verdict.*;

/**
 * 在同一输入版本内先定位逻辑服务，再用该判定限定可达的处理端点
 * 服务名沿用当前环境的生效结果，不把客户端上下文或仓库目录当作名称
 */
record FeignResolver(TaskBudget budget, Runnable check, Consumer<SemanticRecord> add,
                     List<SemanticRecord> services, EndpointCatalog endpoints, String environment,
                     Map<String, SemanticRecord> records, Set<String> incompleteServices,
                     Set<Optional<String>> missingBindings) {

    void resolve(FeignSemantics.Request declaration) {
        check.run();
        SemanticRecord request = declaration.record();
        SemanticRecord target = locate(declaration.client(), request, declaration.serviceId());
        add.accept(target);
        add.accept(match(request, target));
    }

    /**
     * 已生效的人工绑定优先于同仓自动名称，跨仓同名服务不分先后
     * 调用方自身未命名不能说明有另一个未命名的目标仓
     */
    private SemanticRecord locate(SemanticRecord client, SemanticRecord request, String callerServiceId) {
        Entity declaration = (Entity) client.fact();
        List<SemanticRecord> inputs = new ArrayList<>(List.of(request, client));
        String stop = switch (declaration.addressKind()) {
            case DIRECT -> "DIRECT_EXTERNAL";
            case UNKNOWN -> "UNKNOWN_ADDRESS";
            case SERVICE -> declaration.nameRef().startsWith("${") ? "MISSING_CONFIG" : null;
        };
        if (stop != null) {
            return decide(request, TARGET_SERVICE, stop.equals("DIRECT_EXTERNAL"), stop, List.of(), inputs, client);
        }
        List<Option> options = new ArrayList<>();
        boolean unnamed = false;
        for (SemanticRecord record : services) {
            check.run();
            Service service = (Service) record.fact();
            if (!service.environment().equals(environment)) {
                continue;
            }
            inputs.add(record);
            unnamed |= service.names().isEmpty() && !record.id().equals(callerServiceId);
            if (service.names().contains(declaration.nameRef())) {
                reserve(options);
                options.add(serviceOption(record));
            }
        }
        if (missingBindings.contains(Optional.of(declaration.nameRef())) || missingBindings.contains(Optional.empty())) {
            return decide(request, TARGET_SERVICE, false, options.isEmpty() ? "MISSING_SOURCE" : "INCOMPLETE_SOURCE",
                    options, inputs, client);
        }
        String reason = switch (options.size()) {
            case 0 -> unnamed ? "UNKNOWN_SERVICE" : "MISSING_SOURCE";
            case 1 -> unnamed ? "UNKNOWN_SERVICE" : options.getFirst().reasons().getFirst();
            default -> "AMBIGUOUS_SERVICE";
        };
        return decide(request, TARGET_SERVICE, !unnamed, reason, options, inputs, client);
    }

    private Option serviceOption(SemanticRecord service) {
        List<String> evidence = new ArrayList<>();
        boolean bound = false;
        for (Basis.Dependency dependency : service.basis().dependencies()) {
            check.run();
            if (dependency.dimension() == SEMANTIC) {
                SemanticRecord input = records.get(dependency.id());
                Configuration config = (Configuration) input.fact();
                bound |= config.bindingRepoKey() != null;
                evidence.addAll(input.basis().evidence());
            }
        }
        return new Option(service.id(), ACCEPT, List.of(bound ? "BINDING" : "APPLICATION_NAME"), evidence);
    }

    /**
     * 在选中的服务内保留所有端点及排除依据。异服务只按已知路径索引补充解释，
     * 上游服务未决时不查找本地端点。每次追加选项前核对含排除项的额度
     */
    private SemanticRecord match(SemanticRecord request, SemanticRecord target) {
        Decision service = (Decision) target.fact();
        List<SemanticRecord> inputs = new ArrayList<>(List.of(request, target));
        if (service.options().isEmpty()) {
            return decide(request, HTTP_MATCH, service.complete(), service.reason(), List.of(), inputs, request);
        }
        Entity entity = (Entity) request.fact();
        HttpMatcher matcher = new HttpMatcher(entity);
        List<Option> options = new ArrayList<>();
        Set<String> selected = new HashSet<>();
        boolean complete = service.complete();
        for (Option choice : service.options()) {
            String id = choice.targetId();
            selected.add(id);
            complete &= !incompleteServices.contains(id);
            for (SemanticRecord endpoint : endpoints.list(id)) {
                check.run();
                reserve(options);
                HttpMatcher.Match result = matcher.compare((Entity) endpoint.fact());
                if (result.verdict() != EXCLUDE && endpoints.conflicting(endpoint.id())) {
                    result = new HttpMatcher.Match(DISPUTED, "DUPLICATE_MAPPING");
                } else if (choice.verdict() == POSSIBLE && result.verdict() == ACCEPT) {
                    result = new HttpMatcher.Match(POSSIBLE, service.reason());
                }
                options.add(new Option(endpoint.id(), result.verdict(), List.of(result.reason()),
                        endpoint.basis().evidence()));
                inputs.add(endpoint);
            }
        }
        excludeOtherServices(entity, matcher, selected, options, inputs);
        String reason = reason(service, options, complete);
        return decide(request, HTTP_MATCH, complete, reason, options, inputs, request);
    }

    private void excludeOtherServices(Entity request, HttpMatcher matcher, Set<String> selected, List<Option> options,
                                      List<SemanticRecord> inputs) {
        Set<String> others = new HashSet<>();
        for (SemanticRecord record : services) {
            check.run();
            Service owner = (Service) record.fact();
            if (owner.environment().equals(environment) && !owner.names().isEmpty() && !selected.contains(record.id())) {
                others.add(record.id());
            }
        }
        if (!others.isEmpty()) {
            endpoints.samePath(request.segments(), others, methods -> matcher.method(methods) == ACCEPT, endpoint -> {
                check.run();
                reserve(options);
                options.add(new Option(endpoint.id(), EXCLUDE, List.of("SERVICE"), endpoint.basis().evidence()));
                inputs.add(endpoint);
            });
        }
    }

    /**
     * 可达冲突优先。上游范围不完整或服务仍有歧义时沿用其依据，
     * 只有在完整目录中才能认定没有路由或唯一命中
     */
    private static String reason(Decision service, List<Option> options, boolean complete) {
        List<Option> viable = options.stream().filter(item -> item.verdict() != EXCLUDE).toList();
        if (viable.stream().anyMatch(item -> item.verdict() == DISPUTED)) {
            return "DUPLICATE_MAPPING";
        }
        if (complete && viable.isEmpty()) {
            return "NO_ROUTE";
        }
        if (service.state() != RESOLVED) {
            return service.reason();
        }
        if (!complete) {
            return "INCOMPLETE_SOURCE";
        }
        return viable.stream().filter(item -> item.verdict() == POSSIBLE)
                .map(item -> item.reasons().getFirst()).min(String::compareTo)
                .orElse(viable.size() == 1 ? "UNIQUE" : "AMBIGUOUS_MAPPING");
    }

    private void reserve(List<Option> options) {
        if (!budget.fits(OPTIONS, options.size(), 1)) {
            throw new TaskException(RESOURCE_LIMIT);
        }
    }

    private SemanticRecord decide(SemanticRecord request, RelationKind kind, boolean complete, String reason,
                                  List<Option> options, List<SemanticRecord> inputs, SemanticRecord source) {
        Entity entity = (Entity) request.fact();
        Decision decision = Decision.resolve(request.id(), kind, List.of("direct", entity.slot()), complete,
                reason, options, budget);
        List<String> evidence = new ArrayList<>(source.basis().evidence());
        for (Option option : options) {
            check.run();
            evidence.addAll(option.sourceEvidenceIds());
        }
        Basis basis = Basis.derive("feign." + kind.name(), "1",
                evidence.stream().distinct().map(records::get).toList(), inputs);
        return request.version().record(decision, basis);
    }
}
