package io.foliumprism.execution.capability;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 宿主的受信白名单。进程自报信息和工作区配置均不能向此表追加能力
 */
final class CapabilityRegistry {

    static final CapabilityRegistry BUILTIN = new CapabilityRegistry(List.of(
            new Capability("CONFIG", 1, Map.of(), Set.of("YAML", "PROPERTIES"),
                    Set.of("CONFIG_FIELD", "CONFIG_END", "CONFIG_REJECTED")),
            new Capability("JAVA", 1, Map.of(), Set.of("JAVA"),
                    Set.of("JAVA_DECLARATION", "JAVA_CALL", "JAVA_END", "JAVA_REJECTED")),
            new Capability("SPRING_MVC", 1, Map.of("JAVA", 1), Set.of("JAVA"), Set.of("MVC_ANNOTATION")),
            new Capability("OPEN_FEIGN", 1, Map.of("JAVA", 1), Set.of("JAVA"), Set.of("MVC_ANNOTATION"))));

    private final Map<String, Capability> entries;

    CapabilityRegistry(Collection<Capability> definitions) {
        Map<String, Capability> unique = new TreeMap<>();
        for (Capability capability : definitions) {
            if (unique.putIfAbsent(capability.id(), capability) != null) {
                throw new IllegalArgumentException("解析能力重复");
            }
        }
        entries = Map.copyOf(unique);
        resolve(entries.keySet());
    }

    AnalysisPlan resolve(Collection<String> requested) {
        Map<String, Capability> enabled = new LinkedHashMap<>();
        Set<String> visiting = new HashSet<>();
        for (String id : new TreeSet<>(requested)) {
            include(id, enabled, visiting);
        }
        return new AnalysisPlan(Set.copyOf(requested), enabled);
    }

    /**
     * 对受信的有限注册表按依赖优先遍历。同层按名称排序，已完成项共享，当前路径重复即为环
     */
    private void include(String id, Map<String, Capability> enabled, Set<String> visiting) {
        if (enabled.containsKey(id)) {
            return;
        }
        if (!visiting.add(id)) {
            throw new IllegalArgumentException("解析能力存在循环依赖");
        }
        Capability item = get(id);
        for (String key : new TreeSet<>(item.dependencies().keySet())) {
            if (get(key).version() != item.dependencies().get(key)) {
                throw new IllegalArgumentException("依赖的事实版本不兼容");
            }
            include(key, enabled, visiting);
        }
        visiting.remove(id);
        enabled.put(id, item);
    }

    Set<String> ids() {
        return entries.keySet();
    }

    Capability get(String id) {
        Capability capability = entries.get(id);
        if (capability == null) {
            throw new IllegalArgumentException("未知解析能力");
        }
        return capability;
    }
}
