package io.foliumprism.model.entity;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.entity.enums.MethodMode;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.ResourceLimit.MEMORY_BYTES;
import static io.foliumprism.api.task.enums.ResourceLimit.RECORDS;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;

/**
 * 按声明顺序展开已核对来源的直接 MVC 映射，保留每个前缀和方法路径的独立槽位
 */
public final class MvcMapping {

    private static final Set<String> REQUEST_METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    private MvcMapping() {}

    /**
     * 一个映射注解，属性数组保留原顺序
     */
    public record Input(String annotation, List<Attribute> attributes, String evidenceId) {

        public Input {
            attributes = List.copyOf(attributes);
        }
    }

    /**
     * 一个属性元素，无法确定值时保留空引用和证据
     */
    public record Attribute(String key, String value, String evidenceId, boolean restricted) {

        public Attribute(String key, String value, String evidenceId) {
            this(key, value, evidenceId, false);
        }

        public Attribute {
            if (restricted || value != null && DisclosurePolicy.restrictedMapping(key, value)) {
                value = null;
                restricted = true;
            } else if (value != null && (value.contains("${") || value.contains("#{"))) {
                value = null;
            }
        }

        String unknownReason() {
            if (restricted) {
                return "RESTRICTED";
            }
            return value == null ? "DYNAMIC" : null;
        }

        @Override
        @JsonValue
        public String toString() {
            return "注解属性已省略";
        }
    }

    /**
     * 一个端点展开项，前缀和方法路径序号从零开始，路径片段按类和方法顺序排列
     */
    public record Route(int prefixIndex, int pathIndex, String prefix, List<String> pathParts, HttpMethods methods,
                        List<Condition> conditions, boolean uncertain) {}

    /**
     * 按类路径声明返回前缀，省略类映射时仅有空前缀
     */
    public static List<String> prefixes(Input type) {
        return paths(type).stream().map(Path::value).toList();
    }

    private record Path(String value, Condition unknown) {

        private static Path unknown(String reason, String evidenceId) {
            return new Path("", new Condition("PATH", reason, null, false, evidenceId));
        }

        private List<?> payload() {
            return unknown == null ? List.of(value) : List.of(value, unknown.tuple());
        }
    }

    /**
     * 同值别名只展开一次。别名冲突时保留注解证据，不按读取顺序选边
     */
    private static List<Path> paths(Input input) {
        if (input == null) {
            return List.of(new Path("", null));
        }
        if (input.annotation().equals("UNRESOLVED_MAPPING")) {
            return List.of(Path.unknown("UNRESOLVED_MAPPING", input.evidenceId()));
        }
        List<Attribute> values = input.attributes().stream().filter(item -> "value".equals(item.key())).toList();
        List<Attribute> paths = input.attributes().stream().filter(item -> "path".equals(item.key())).toList();
        if (!paths.isEmpty() && !values.isEmpty()) {
            // 未能取得值时不能据此断定两个别名相斥
            for (List<Attribute> alias : List.of(paths, values)) {
                for (Attribute item : alias) {
                    String reason = item.unknownReason();
                    if (reason != null) {
                        return List.of(Path.unknown(reason, item.evidenceId()));
                    }
                }
            }
            if (!paths.stream().map(Attribute::value).toList().equals(values.stream().map(Attribute::value).toList())) {
                return List.of(Path.unknown("ALIAS_CONFLICT", input.evidenceId()));
            }
        }
        List<Attribute> selected = paths.isEmpty() ? values : paths;
        return selected.isEmpty() ? List.of(new Path("", null)) : selected.stream().map(MvcMapping::path).toList();
    }

    /**
     * 仅公开静态子集。未支持的模式保留分类和源位置，不编译用户正则或求值表达式
     */
    private static Path path(Attribute item) {
        String value = item.value();
        String reason = item.unknownReason();
        if (reason != null) {
            return Path.unknown(reason, item.evidenceId());
        }
        if (value.startsWith("//")) {
            return Path.unknown("RESTRICTED", item.evidenceId());
        }
        if (Entity.permittedPath(value)) {
            return new Path(value, null);
        }
        if (value.contains("{") && value.contains(":")) {
            return Path.unknown("REGEX", item.evidenceId());
        }
        if (value.contains("*") || value.contains("?")) {
            return Path.unknown("WILDCARD", item.evidenceId());
        }
        return Path.unknown("UNSUPPORTED", item.evidenceId());
    }

    /**
     * 先列类前缀，再按方法路径顺序逐项交付。类映射缺省时传 null
     * 展开项数和规范载荷在首项交付前核对预算，逐项执行任务检查
     *
     * @throws TaskException 展开规模超过任务预算或任务检查中止
     * @throws IllegalArgumentException 方法注解不在直接映射范围内
     */
    public static void forEach(Input type, Input method, TaskBudget budget, Runnable check, Consumer<Route> accept) {
        check.run();
        List<Path> prefixes = paths(type);
        List<Path> paths = paths(method);
        HttpMethods methods = methods(type, method);
        long count = (long) prefixes.size() * paths.size();
        long bytes = budget.limit(MEMORY_BYTES);
        if (!budget.fits(RECORDS, 0, count)) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        // 按复用次数预检规范载荷，避免先构造笛卡尔积。完整记录另由图构建器累计计费
        bytes = remaining(bytes, prefixes.stream().map(Path::payload).toList(), paths.size());
        bytes = remaining(bytes, paths.stream().map(Path::payload).toList(), prefixes.size());
        List<Condition> common = MvcConditions.combine(type, method);
        remaining(bytes, List.of(methods.data(), common.stream().map(Condition::tuple).toList()), count);
        for (int index = 0; index < prefixes.size(); index++) {
            Path prefix = prefixes.get(index);
            for (int pathIndex = 0; pathIndex < paths.size(); pathIndex++) {
                Path path = paths.get(pathIndex);
                check.run();
                List<String> parts = type == null ? List.of(path.value()) : List.of(prefix.value(), path.value());
                List<Condition> conditions = new ArrayList<>(common);
                if (prefix.unknown() != null) {
                    conditions.add(prefix.unknown());
                }
                if (path.unknown() != null) {
                    conditions.add(path.unknown());
                }
                accept.accept(new Route(index, pathIndex, prefix.value(), parts, methods, List.copyOf(conditions),
                        methods.mode() == MethodMode.UNKNOWN || conditions.stream().anyMatch(item -> !item.known())));
            }
        }
    }

    /**
     * Spring 的类级和方法级声明方法集合取并集，均未限定才是 ANY
     * 任一枚举值未解时整个集合仍不可确定
     */
    private static HttpMethods methods(Input type, Input method) {
        if (type != null && type.annotation().equals("UNRESOLVED_MAPPING")) {
            return HttpMethods.unknown();
        }
        Set<String> values = new HashSet<>();
        switch (method.annotation()) {
            case "GetMapping" -> values.add("GET");
            case "PostMapping" -> values.add("POST");
            case "PutMapping" -> values.add("PUT");
            case "DeleteMapping" -> values.add("DELETE");
            case "PatchMapping" -> values.add("PATCH");
            case "RequestMapping" -> {}
            default -> throw new IllegalArgumentException("不支持的请求映射");
        }
        for (Input input : type == null ? List.of(method) : List.of(type, method)) {
            for (Attribute item : input.attributes()) {
                if ("method".equals(item.key())) {
                    if (!"RequestMapping".equals(input.annotation()) || item.value() == null
                            || !REQUEST_METHODS.contains(item.value())) {
                        return HttpMethods.unknown();
                    }
                    values.add(item.value());
                }
            }
        }
        return values.isEmpty() ? HttpMethods.any() : new HttpMethods(MethodMode.SET, List.copyOf(values));
    }

    private static long remaining(long bytes, Object value, long copies) {
        long size = CanonicalJson.sizeWithin(value, bytes / copies);
        if (size < 0) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        return bytes - size * copies;
    }
}
