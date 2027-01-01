package io.foliumprism.execution.capability;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 内置提取契约。版本只约束本能力的事实格式，依赖项声明所需的精确版本
 */
record Capability(String id, int version, Map<String, Integer> dependencies, Set<String> inputs, Set<String> facts) {

    private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    static final Set<String> KINDS = Set.of("JAVA", "PROPERTIES", "YAML");

    Capability {
        dependencies = Map.copyOf(dependencies);
        inputs = Set.copyOf(inputs);
        facts = Set.copyOf(facts);
        if (!NAME.matcher(id).matches() || id.equals("INPUT") || version < 1
                || inputs.isEmpty() || !KINDS.containsAll(inputs) || facts.isEmpty()
                || facts.stream().anyMatch(name -> !NAME.matcher(name).matches())
                || dependencies.entrySet().stream().anyMatch(entry -> !NAME.matcher(entry.getKey()).matches()
                || entry.getValue() < 1)) {
            throw new IllegalArgumentException("无效的解析能力声明");
        }
    }
}
