package io.foliumprism.execution.capability;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次模块交付的不可变能力范围。补齐依赖只改变提取步骤，不改变已获准的输入槽位
 */
public final class AnalysisPlan {

    private final Set<String> requested;
    private final Map<String, Capability> enabled;
    private final List<List<Object>> versions;

    AnalysisPlan(Set<String> requested, Map<String, Capability> enabled) {
        this.requested = Set.copyOf(requested);
        this.enabled = Collections.unmodifiableMap(new LinkedHashMap<>(enabled));
        versions = enabled.keySet().stream().sorted().map(id -> List.<Object>of(id, enabled.get(id).version())).toList();
    }

    /**
     * 固定输入只核验内容。完整工程需要服务身份、服务端与客户端，语言能力由依赖补齐
     */
    public static AnalysisPlan forTask(boolean identify) {
        return request(identify ? Set.of("CONFIG", "SPRING_MVC", "OPEN_FEIGN") : Set.of());
    }

    /**
     * 从内置能力中解析请求，空集合只核验输入。未知标识直接拒绝
     */
    public static AnalysisPlan request(Collection<String> ids) {
        return CapabilityRegistry.BUILTIN.resolve(ids);
    }

    /**
     * 直接请求的能力，不含自动补齐项
     */
    public Set<String> requested() {
        return requested;
    }

    /**
     * 按依赖优先排列的完整执行集合
     */
    public Set<String> enabled() {
        return enabled.keySet();
    }

    /**
     * 按标识排序的协商条目，每项依次是名称与事实格式版本
     */
    public List<List<Object>> versions() {
        return versions;
    }

    /**
     * 能力注册与模块封装共用同一组可交付输入
     */
    public static boolean supportsInput(String kind) {
        return Capability.KINDS.contains(kind);
    }

    /**
     * 仅对当前槽位适用的能力创建接收器
     */
    public boolean accepts(String id, String input) {
        Capability entry = enabled.get(id);
        return entry != null && entry.inputs().contains(input);
    }

    /**
     * 校验当前能力、文件类型及事实类型的联合授权
     */
    public boolean permits(String id, String input, String code) {
        return accepts(id, input) && enabled.get(id).facts().contains(code);
    }
}
