package io.foliumprism.worker.protocol;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 受信 Worker 内置能力白名单。宿主只能选取已编入进程的版本，不能指定实现或路径
 */
final class CapabilityRegistry {

    static final CapabilityRegistry BUILTIN = builtIn();

    private final Map<String, Capability> entries;

    private static CapabilityRegistry builtIn() {
        Extractor java = JavaFacts::prepare;
        return new CapabilityRegistry(
                new Capability("CONFIG", 1, Map.of(), Set.of("YAML", "PROPERTIES"),
                        Set.of("CONFIG_FIELD", "CONFIG_END"), Set.of("CONFIG_REJECTED"), ConfigFacts::prepare),
                new Capability("JAVA", 1, Map.of(), Set.of("JAVA"),
                        Set.of("JAVA_DECLARATION", "JAVA_CALL", "JAVA_END"), Set.of("JAVA_REJECTED"), java),
                new Capability("OPEN_FEIGN", 1, Map.of("JAVA", 1), Set.of("JAVA"),
                        Set.of("MVC_ANNOTATION"), Set.of(), java),
                new Capability("SPRING_MVC", 1, Map.of("JAVA", 1), Set.of("JAVA"),
                        Set.of("MVC_ANNOTATION"), Set.of(), java));
    }

    CapabilityRegistry(Capability... capabilities) {
        Map<String, Capability> registered = new LinkedHashMap<>();
        for (Capability capability : capabilities) {
            if (registered.put(capability.id(), capability) != null) {
                throw new IllegalArgumentException("重复注册能力");
            }
        }
        entries = resolve(registered);
    }

    /**
     * 注册和握手都在各自的封闭集合内验证依赖。按依赖优先调度，同层按标识稳定排序
     */
    private static Map<String, Capability> resolve(Map<String, Capability> available) {
        Map<String, Capability> resolved = new LinkedHashMap<>();
        Set<String> visiting = new HashSet<>();
        for (Capability capability : new TreeMap<>(available).values()) {
            include(capability, available, resolved, visiting);
        }
        return Collections.unmodifiableMap(resolved);
    }

    private static void include(Capability capability, Map<String, Capability> available,
                                Map<String, Capability> resolved, Set<String> visiting) {
        if (resolved.containsKey(capability.id())) {
            return;
        }
        if (!visiting.add(capability.id())) {
            throw new IllegalArgumentException("循环能力依赖");
        }
        new TreeMap<>(capability.dependencies()).forEach((id, version) -> {
            Capability dependency = available.get(id);
            if (dependency == null || dependency.version() != version) {
                throw new IllegalArgumentException("能力依赖或版本不存在");
            }
            include(dependency, available, resolved, visiting);
        });
        visiting.remove(capability.id());
        resolved.put(capability.id(), capability);
    }

    Map<String, Capability> select(Object requested) {
        if (!(requested instanceof List<?> pairs) || pairs.size() > entries.size()) {
            throw new IllegalArgumentException("能力列表无效");
        }
        Map<String, Capability> selected = new LinkedHashMap<>();
        String previous = "";
        for (Object entry : pairs) {
            if (!(entry instanceof List<?> pair) || pair.size() != 2 || !(pair.getFirst() instanceof String id)) {
                throw new IllegalArgumentException("能力格式无效");
            }
            Capability capability = entries.get(id);
            if (id.compareTo(previous) <= 0 || capability == null
                    || !(pair.getLast() instanceof Integer version) || version != capability.version()) {
                throw new IllegalArgumentException("能力或版本不受支持");
            }
            selected.put(id, capability);
            previous = id;
        }
        return resolve(selected);
    }

    record Capability(String id, int version, Map<String, Integer> dependencies, Set<String> inputKinds,
                      Set<String> facts, Set<String> problems, Extractor extractor) {

        private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

        Capability {
            dependencies = Map.copyOf(dependencies);
            inputKinds = Set.copyOf(inputKinds);
            facts = Set.copyOf(facts);
            problems = Set.copyOf(problems);
            if (!NAME.matcher(id).matches() || id.equals("INPUT") || version <= 0 || inputKinds.isEmpty()
                    || !WorkerMain.INPUT_LIMITS.keySet().containsAll(inputKinds)
                    || extractor == null || facts.isEmpty() || !Collections.disjoint(facts, problems)
                    || facts.stream().anyMatch(code -> !NAME.matcher(code).matches())
                    || problems.stream().anyMatch(code -> !NAME.matcher(code).matches())) {
                throw new IllegalArgumentException("能力契约无效");
            }
        }
    }
}
