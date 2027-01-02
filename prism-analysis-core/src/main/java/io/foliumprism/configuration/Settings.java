package io.foliumprism.configuration;

import io.foliumprism.workspace.enums.OutputNaming;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 记录逐项覆盖后的配置。未指定的键留给预算及输出策略决定默认值
 *
 * @param values 规范化后的配置，大小统一为十进制字节数
 * @param sources 各配置值的来源，与值的键集相同
 */
public record Settings(Map<String, String> values, Map<String, Source> sources) {

    private static final Set<String> COUNTS = Set.of("budget.max-repos", "budget.max-files",
            "budget.max-entries", "budget.max-records", "budget.max-relations", "budget.timeout-ms");
    private static final Set<String> SIZES = Set.of("budget.max-input-size", "budget.max-package-size",
            "budget.max-temp-size");
    private static final Pattern QUANTITY = Pattern.compile("([1-9][0-9]{0,18})(B|KiB|MiB|GiB)?");
    private static final Map<String, Long> UNITS = Map.of(
            "B", 1L, "KiB", 1L << 10, "MiB", 1L << 20, "GiB", 1L << 30);

    /**
     * 配置取值的作用域
     */
    public enum Source {

        /**
         * 受信主目录中的用户设置
         */
        GLOBAL,
        /**
         * 当前主体私有的工作区登记
         */
        WORKSPACE,
        /**
         * 仅用于当前请求的显式选项
         */
        RUNTIME
    }

    /**
     * 冻结配置与来源，拒绝来源缺失或多余的配置
     *
     * @param values 配置键值对
     * @param sources 逐项来源
     */
    public Settings {
        sources = Map.copyOf(sources);
        if (!values.keySet().equals(sources.keySet())) {
            throw new IllegalArgumentException("配置与来源不匹配");
        }
        Map<String, String> normalized = new HashMap<>();
        values.forEach((key, value) -> normalized.put(key, normalize(key, value)));
        values = Map.copyOf(normalized);
    }

    /**
     * 按全局、工作区、本次执行的顺序逐键覆盖，拒绝任一层的非法值
     *
     * @param global 用户全局配置
     * @param workspace 工作区覆盖
     * @param runtime 本次参数
     * @return 合并结果
     */
    public static Settings merge(Map<String, String> global, Map<String, String> workspace,
                                 Map<String, String> runtime) {
        Map<String, String> values = new HashMap<>();
        Map<String, Source> sources = new HashMap<>();
        overlay(values, sources, global, Source.GLOBAL);
        overlay(values, sources, workspace, Source.WORKSPACE);
        overlay(values, sources, runtime, Source.RUNTIME);
        return new Settings(values, sources);
    }

    private static void overlay(Map<String, String> values, Map<String, Source> sources,
                                Map<String, String> layer, Source source) {
        layer.forEach((key, value) -> {
            values.put(key, normalize(key, value));
            sources.put(key, source);
        });
    }

    /**
     * 解析受信用户配置的单文档 YAML，按全局层标记来源
     *
     * @param yaml 不超过 64 KiB 的 UTF-8 内容
     * @return 规范化后的配置
     * @throws IllegalArgumentException 版本、结构、键或取值不合法
     */
    public static Settings parse(byte[] yaml) {
        return merge(SettingsYaml.read(yaml), Map.of(), Map.of());
    }

    static void requireKey(String key) {
        if (key == null || (!"budget.mode".equals(key) && !"output.naming".equals(key)
                && !COUNTS.contains(key) && !SIZES.contains(key))) {
            throw new IllegalArgumentException("未知配置项");
        }
    }

    static boolean isCount(String key) {
        return COUNTS.contains(key);
    }

    static String normalize(String key, String value) {
        requireKey(key);
        if (value == null) {
            throw new IllegalArgumentException("缺少配置值 " + key);
        }
        if ("budget.mode".equals(key)) {
            if (Set.of("auto", "conservative", "custom").contains(value)) {
                return value;
            }
        } else if ("output.naming".equals(key)) {
            OutputNaming.from(value);
            return value;
        } else {
            Matcher quantity = QUANTITY.matcher(value);
            if (quantity.matches() && (quantity.group(2) == null || SIZES.contains(key))) {
                long unit = quantity.group(2) == null ? 1 : UNITS.get(quantity.group(2));
                try {
                    return Long.toString(Math.multiplyExact(Long.parseLong(quantity.group(1)), unit));
                } catch (ArithmeticException | NumberFormatException overflow) {
                    throw new IllegalArgumentException("配置数值超界 " + key);
                }
            }
        }
        throw new IllegalArgumentException("配置值无效 " + key);
    }
}
