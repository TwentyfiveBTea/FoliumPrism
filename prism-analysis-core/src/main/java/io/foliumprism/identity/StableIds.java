package io.foliumprism.identity;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.foliumprism.identity.CanonicalJson.hash;
import static io.foliumprism.identity.CanonicalJson.sortedUnique;

/**
 * 根据版本化的逻辑键和已核验的字段投影计算稳定标识
 *
 * <p>宿主负责核实仓库归属、授权和清单内容，标识本身不代表访问许可
 * 所有参数均须非空引用，不合约束时拒绝计算
 */
public final class StableIds {

    private static final int VERSION = 1;
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9._-]{0,63}");
    private static final Pattern TYPE = Pattern.compile("[A-Z]+(?:_[A-Z]+)*+");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ID = Pattern.compile("[a-z_]+_[0-9a-f]{64}");
    private static final Set<String> DIMENSIONS = Set.of("SEMANTIC", "LOCATION", "BASIS");

    /**
     * 三份独立的维度摘要和绑定逻辑标识后的修订摘要
     *
     * @param semanticHash 语义摘要
     * @param locationHash 原文位置摘要
     * @param basisHash 规则及依赖依据摘要
     * @param revisionId 整体修订摘要
     */
    public record Revision(String semanticHash, String locationHash, String basisHash, String revisionId) {}

    private StableIds() {}

    /**
     * 按已登记的仓库键生成逻辑标识
     *
     * @param workspace 工作区 UUIDv4
     * @param repositoryKey 已核验的逻辑仓库键
     * @return 仓库标识
     */
    public static String repository(UUID workspace, String repositoryKey) {
        return logical(workspace, "REPOSITORY", List.of(repositoryKey));
    }

    /**
     * 按仓库与选定源集生成模块标识
     *
     * @param workspace 工作区 UUIDv4
     * @param repositoryId 所属仓库标识
     * @param moduleKey 逻辑模块键
     * @param sourceSet 生产源集 main
     * @return 模块标识
     */
    public static String module(UUID workspace, String repositoryId, String moduleKey, String sourceSet) {
        return logical(workspace, "MODULE", List.of(repositoryId, moduleKey, sourceSet));
    }

    /**
     * 按仓内路径生成文件标识，保留路径大小写
     *
     * @param workspace 工作区 UUIDv4
     * @param repositoryId 所属仓库标识
     * @param path 使用正斜线分隔的规范仓内相对路径
     * @return 文件标识
     */
    public static String file(UUID workspace, String repositoryId, String path) {
        return logical(workspace, "FILE", List.of(repositoryId, path));
    }

    /**
     * 计算逻辑标识，工作区和输入之外的记录由事实生产方核实键的字段语义
     *
     * @param workspace 工作区 UUIDv4
     * @param recordType 大写记录类型
     * @param key 记录字典定义的有序键元组
     * @return 带小写类型前缀的逻辑标识
     * @throws IllegalArgumentException 工作区、记录类型或输入键不合法
     */
    public static String logical(UUID workspace, String recordType, List<?> key) {
        String prefix = prefix(recordType);
        boolean valid = switch (recordType) {
            case "WORKSPACE" -> key.isEmpty();
            case "REPOSITORY" -> key.size() == 1 && isKey(key.getFirst());
            case "MODULE" -> key.size() == 3 && isId(key.getFirst(), "repository_")
                    && isKey(key.get(1)) && "main".equals(key.get(2));
            case "FILE" -> key.size() == 2 && isId(key.getFirst(), "repository_")
                    && key.get(1) instanceof String path && relative(path);
            default -> !key.isEmpty();
        };
        if (!valid) {
            throw new IllegalArgumentException("无效的逻辑键");
        }
        return prefix + hash(List.of("id", VERSION, workspaceKey(workspace), recordType, key));
    }

    /**
     * 计算首版逻辑覆盖范围，不接受物理绑定和输出选项
     *
     * @param workspace 工作区 UUIDv4
     * @param dataset 数据集标签
     * @param environment 环境标签
     * @param modules 仓库键、模块键及源集的三元组集合，每仓一项
     * @param policy 显式生产源集策略和可选的生成源码选择
     * @param capabilities 启用的分析能力
     * @return 范围摘要
     * @throws IllegalArgumentException 选择重复或范围不符合约束
     */
    public static String scope(UUID workspace, String dataset, String environment, List<List<String>> modules,
                               Map<String, ?> policy, List<String> capabilities) {
        if (!isKey(dataset) || !isKey(environment) || modules.isEmpty()
                || !capabilities.equals(List.of("e01.direct"))) {
            throw new IllegalArgumentException("无效的分析范围");
        }
        Set<String> repositories = new HashSet<>();
        for (List<String> module : modules) {
            if (module.size() != 3 || !isKey(module.getFirst()) || !isKey(module.get(1))
                    || !"main".equals(module.get(2)) || !repositories.add(module.getFirst())) {
                throw new IllegalArgumentException("无效或重复的仓库选择");
            }
        }
        return hash(List.of("scope", VERSION, workspaceKey(workspace), dataset, environment,
                sortedUnique(modules), policy(policy, repositories), capabilities));
    }

    /**
     * 按范围及输入清单计算输入标识
     *
     * @param scopeId 对应范围摘要
     * @param manifest 生产方已按逻辑键排序并校验完整性的清单，保留依赖顺序
     * @return 输入摘要
     * @throws IllegalArgumentException 摘要或清单顶层字段不合约束
     */
    public static String input(String scopeId, Map<String, ?> manifest) {
        if (!HASH.matcher(scopeId).matches() || !manifest.keySet().equals(Set.of("name", "repositories", "bindings"))) {
            throw new IllegalArgumentException("无效的范围或输入清单");
        }
        return hash(List.of("input", VERSION, scopeId, manifest));
    }

    /**
     * 计算引擎、解析器、语言、平台类型库、规则及语义选项共同决定的配置标识
     *
     * @param profile 已核验的分析配置，不含运行参数
     * @return 分析配置摘要
     * @throws IllegalArgumentException 配置字段、类型或规则集合不合约束
     */
    public static String profile(Map<String, ?> profile) {
        if (!profile.keySet().equals(Set.of("engine", "parser", "language", "platform", "rules", "options"))
                || !label(profile.get("engine")) || !versioned(profile.get("parser"), 2)
                || !(profile.get("language") instanceof List<?> language) || !versioned(language, 3)
                || !(language.getLast() instanceof Boolean)
                || !(profile.get("platform") instanceof List<?> platform) || !versioned(platform, 3)
                || !digest(platform.getLast()) || !(profile.get("options") instanceof Map<?, ?> options)
                || !options.keySet().equals(Set.of("encoding", "resolution_policy", "projection_policy"))
                || !options.values().stream().allMatch(StableIds::label)) {
            throw new IllegalArgumentException("无效的分析配置");
        }
        return hash(List.of("profile", VERSION, Map.of("engine", profile.get("engine"),
                "parser", profile.get("parser"), "language", language, "platform", platform,
                "rules", rules(profile.get("rules")), "options", options)));
    }

    /**
     * 分别计算语义、原文位置和判定依据，再与逻辑标识合成修订
     *
     * @param recordType 大写记录类型
     * @param id 该类型的逻辑标识
     * @param data 生产方已按记录字典规范化的语义字段
     * @param location 独立的原文位置字段，无位置用空对象
     * @param basis 直接证据、依赖维度和规则的三个唯一集合
     * @return 三个维度摘要及修订标识
     * @throws IllegalArgumentException 标识不匹配、投影重叠或依据不符合约束
     */
    public static Revision revision(String recordType, String id, Map<String, ?> data, Map<String, ?> location,
                                    Map<String, ?> basis) {
        if (!isId(id, prefix(recordType)) || !Collections.disjoint(data.keySet(), location.keySet())
                || !Collections.disjoint(data.keySet(), basis.keySet())
                || !Collections.disjoint(location.keySet(), basis.keySet())) {
            throw new IllegalArgumentException("无效的标识或重叠的修订字段");
        }
        String semantic = hash(List.of("semantic", VERSION, recordType, data));
        String position = hash(List.of("location", VERSION, location));
        String reasons = hash(List.of("basis", VERSION, basis(id, basis)));
        String revision = hash(List.of("rev", VERSION, id, semantic, position, reasons));
        return new Revision(semantic, position, reasons, revision);
    }

    /**
     * 每项直接证据至少引用其位置维度，跨记录的实际摘要一致性由事实生产方检查
     */
    private static Map<String, ?> basis(String id, Map<String, ?> basis) {
        if (basis.size() != 3 || !(basis.get("dependencies") instanceof List<?> dependencies)
                || !(basis.get("source_evidence_ids") instanceof List<?> evidence)) {
            throw new IllegalArgumentException("缺少修订依据");
        }
        Map<String, Set<String>> dimensions = new HashMap<>();
        for (Object item : dependencies) {
            if (!(item instanceof List<?> tuple) || tuple.size() != 3 || !(tuple.getFirst() instanceof String target)
                    || !ID.matcher(target).matches() || target.equals(id) || !(tuple.get(1) instanceof String dimension)
                    || !DIMENSIONS.contains(dimension) || !digest(tuple.getLast())) {
                throw new IllegalArgumentException("无效的修订依赖");
            }
            if (!dimensions.computeIfAbsent(target, key -> new HashSet<>()).add(dimension)) {
                throw new IllegalArgumentException("同一依赖维度只能引用一个摘要");
            }
        }
        for (Object source : evidence) {
            if (!isId(source, "source_evidence_")
                    || !dimensions.getOrDefault(source, Set.of()).contains("LOCATION")) {
                throw new IllegalArgumentException("直接证据缺少位置依据");
            }
        }
        return Map.of("source_evidence_ids", sortedUnique(evidence), "dependencies", sortedUnique(dependencies),
                "rules", rules(basis.get("rules")));
    }

    private static List<?> rules(Object value) {
        if (!(value instanceof List<?> rules) || !rules.stream().allMatch(rule -> versioned(rule, 2))) {
            throw new IllegalArgumentException("无效的规则修订");
        }
        return sortedUnique(rules);
    }

    private static boolean versioned(Object value, int size) {
        return value instanceof List<?> tuple && tuple.size() == size && label(tuple.getFirst()) && label(tuple.get(1));
    }

    private static boolean label(Object value) {
        return value instanceof String text && !text.isBlank() && !text.contains("/") && !text.contains("\\")
                && text.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean digest(Object value) {
        return value instanceof String text && HASH.matcher(text).matches();
    }

    private static Map<String, ?> policy(Map<String, ?> policy, Set<String> repositories) {
        if (!"EXPLICIT_MAIN".equals(policy.get("mode"))) {
            throw new IllegalArgumentException("无效的纳入策略");
        }
        if (policy.size() == 1) {
            return policy;
        }
        if (policy.size() != 2 || !(policy.get("generated_sources") instanceof List<?> generated)) {
            throw new IllegalArgumentException("无效的生成源码选择");
        }
        for (Object item : generated) {
            if (!(item instanceof List<?> pair) || pair.size() != 2
                    || !repositories.contains(pair.getFirst())
                    || !(pair.getLast() instanceof String root) || !relative(root)) {
                throw new IllegalArgumentException("无效的生成源码路径");
            }
        }
        return Map.of("mode", "EXPLICIT_MAIN", "generated_sources", sortedUnique(generated));
    }

    private static String workspaceKey(UUID workspace) {
        if (workspace.version() != 4 || workspace.variant() != 2) {
            throw new IllegalArgumentException("工作区标识须为 UUIDv4");
        }
        return workspace.toString();
    }

    private static String prefix(String recordType) {
        if (!TYPE.matcher(recordType).matches()) {
            throw new IllegalArgumentException("无效的记录类型");
        }
        return recordType.toLowerCase(Locale.ROOT) + "_";
    }

    private static boolean isId(Object value, String prefix) {
        return value instanceof String id && id.startsWith(prefix) && HASH.matcher(id.substring(prefix.length())).matches();
    }

    private static boolean isKey(Object value) {
        return value instanceof String key && KEY.matcher(key).matches();
    }

    /**
     * 仅校验规范仓内相对路径的字面形式，不提供访问授权
     */
    public static boolean relative(String path) {
        if (path.contains("\\") || path.contains(":")
                || path.codePoints().anyMatch(Character::isISOControl)) {
            return false;
        }
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) {
                return false;
            }
        }
        return true;
    }
}
