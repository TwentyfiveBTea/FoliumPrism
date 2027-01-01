package io.foliumprism.workspace.project;

import io.foliumprism.model.Basis;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static io.foliumprism.api.task.enums.TaskCode.BINDING_CONFLICT;
import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;

/**
 * 当前工程版本的服务端点目录。仅按静态声明建立索引，不依赖客户端或实际请求
 */
public final class EndpointCatalog {

    private record Route(String serviceId, HttpMethods methods, List<String> segments) {}

    /**
     * 已知条件的查询值。比较维度、运算符和操作数，不要求查询方持有原始证据
     */
    public record Constraint(String dimension, String operator, String value) {}

    private final Map<String, List<SemanticRecord>> services = new HashMap<>();
    private final Map<Route, List<SemanticRecord>> routes = new HashMap<>();
    private final Map<List<String>, List<Route>> paths = new HashMap<>();
    private final Set<String> conflicts = new HashSet<>();

    EndpointCatalog(List<SemanticRecord> endpoints, Runnable check, Consumer<SemanticRecord> add) {
        for (SemanticRecord record : endpoints.stream().sorted(Comparator.comparing(SemanticRecord::id)).toList()) {
            check.run();
            Entity endpoint = (Entity) record.fact();
            services.computeIfAbsent(endpoint.serviceId(), ignored -> new ArrayList<>()).add(record);
            Route route = new Route(endpoint.serviceId(), endpoint.methods(), endpoint.segments());
            routes.computeIfAbsent(route, ignored -> new ArrayList<>()).add(record);
        }
        services.replaceAll((key, values) -> List.copyOf(values));
        routes.replaceAll((key, values) -> {
            check.run();
            if (!key.segments().isEmpty()) {
                paths.computeIfAbsent(key.segments(), ignored -> new ArrayList<>()).add(key);
            }
            if (values.size() > 1) {
                conflicts(values, check, add);
            }
            return List.copyOf(values);
        });
    }

    /**
     * 条件顺序和证据位置不改变静态约束。只有已知条件完全一致且存在不同处理方法时才报冲突
     * 每项引用自身与另一处理方法，避免多个重复声明产生两两组合的依赖
     */
    private void conflicts(List<SemanticRecord> route, Runnable check, Consumer<SemanticRecord> add) {
        Map<Set<Constraint>, List<SemanticRecord>> groups = new HashMap<>();
        for (SemanticRecord record : route) {
            check.run();
            Entity endpoint = (Entity) record.fact();
            if (!endpoint.uncertain()) {
                groups.computeIfAbsent(constraints(endpoint, true), ignored -> new ArrayList<>()).add(record);
            }
        }
        for (List<SemanticRecord> group : groups.values()) {
            SemanticRecord first = group.getFirst();
            String owner = ((Entity) first.fact()).ownerId();
            SemanticRecord other = group.stream().filter(item -> !((Entity) item.fact()).ownerId().equals(owner))
                    .findFirst().orElse(null);
            if (other != null) {
                for (SemanticRecord item : group) {
                    check.run();
                    conflicts.add(item.id());
                    SemanticRecord peer = ((Entity) item.fact()).ownerId().equals(owner) ? other : first;
                    Basis basis = Basis.derive("mvc.mapping.conflict", "1", List.of(), List.of(item, peer));
                    add.accept(item.version().record(new ModelDiagnostic(item.id(), BINDING_CONFLICT, RESOLVE, 0), basis));
                }
            }
        }
    }

    boolean conflicting(String endpointId) {
        return conflicts.contains(endpointId);
    }

    /**
     * 仅用于解释其他服务中的同路径声明，未知路径不能据此加入比较
     * 按服务和方法集合筛选整组，避免逐项读取不相关的映射和限制
     */
    void samePath(List<String> segments, Set<String> serviceIds, Predicate<HttpMethods> methods,
                  Consumer<SemanticRecord> accept) {
        for (Route route : paths.getOrDefault(segments, List.of())) {
            if (serviceIds.contains(route.serviceId()) && methods.test(route.methods())) {
                routes.get(route).forEach(accept);
            }
        }
    }

    private static Set<Constraint> constraints(Entity endpoint, boolean forConflict) {
        Set<Constraint> constraints = new HashSet<>();
        for (Condition condition : endpoint.conditions()) {
            if (condition.known()) {
                String key = condition.dimension();
                String value = condition.value();
                // 分组按 HTTP 比较规则，目录检索和原始证据仍保留声明拼写
                if (forConflict && key.startsWith("HEADER.")) {
                    key = key.toUpperCase(Locale.ROOT);
                    if (condition.operator().equals("PRESENT") || condition.operator().equals("ABSENT")) {
                        value = value.toUpperCase(Locale.ROOT);
                    }
                } else if (forConflict && (key.equals("CONSUMES") || key.equals("PRODUCES"))) {
                    value = value.toLowerCase(Locale.ROOT);
                }
                constraints.add(new Constraint(key, condition.operator(), value));
            }
        }
        return constraints;
    }

    /**
     * 按服务稳定身份列出所有端点，包含路径、方法或条件未确定的声明
     */
    public List<SemanticRecord> list(String serviceId) {
        return services.getOrDefault(serviceId, List.of());
    }

    /**
     * 按完整方法集合及规范化模板段查找声明，仅筛出包含全部指定已知条件的记录，不推断请求能否命中
     */
    public List<SemanticRecord> find(String serviceId, HttpMethods methods, List<String> segments,
                                     Constraint... required) {
        List<SemanticRecord> group = routes.getOrDefault(new Route(serviceId, methods, segments), List.of());
        if (required.length == 0) {
            return group;
        }
        List<Constraint> filters = List.of(required);
        return group.stream().filter(record -> constraints((Entity) record.fact(), false).containsAll(filters)).toList();
    }
}
