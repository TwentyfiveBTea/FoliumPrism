package io.foliumprism.model;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.enums.Dimension;
import io.foliumprism.model.enums.RecordType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static io.foliumprism.model.enums.Dimension.*;

/**
 * 直接证据、实际使用的修订维度及规则版本，不递归嵌套整个对象
 */
public record Basis(List<String> evidence, List<Dependency> dependencies, List<List<String>> rules) {

    private static final Basis EMPTY = new Basis(List.of(), List.of(), List.of());

    /**
     * 记录推导时读到的摘要，封存前须与同一图中的真实记录复核
     */
    public record Dependency(String id, Dimension dimension, String hash) {

        public Dependency(SemanticRecord input, Dimension dimension) {
            this(input.id(), dimension, dimension.hash(input.revision()));
        }

        private List<String> tuple() {
            return List.of(id, dimension.name(), hash);
        }
    }

    public Basis {
        evidence = CanonicalJson.sortedUnique(evidence);
        dependencies = dependencies.stream().sorted(Comparator.comparing(Dependency::id)
                .thenComparing(item -> item.dimension().name())).toList();
        rules = CanonicalJson.sortedUnique(rules.stream().map(List::copyOf).toList());
    }

    public static Basis empty() {
        return EMPTY;
    }

    /**
     * 直接结构事实只依赖对应的原文或人工绑定位置
     */
    public static Basis direct(SemanticRecord... sources) {
        return from(List.of(sources), List.of(), List.of());
    }

    /**
     * 输入事实贡献语义，已有推导链的输入同时贡献依据。仅依赖某一维度时可显式构造依赖项
     */
    public static Basis derive(String rule, String version, List<SemanticRecord> sources, List<SemanticRecord> inputs) {
        return from(sources, inputs, List.of(List.of(rule, version)));
    }

    private static Basis from(List<SemanticRecord> sources, List<SemanticRecord> inputs, List<List<String>> rules) {
        List<Dependency> dependencies = new ArrayList<>();
        for (SemanticRecord source : sources) {
            if (source.fact().type() != RecordType.SOURCE_EVIDENCE) {
                throw new IllegalArgumentException("直接来源必须为证据记录");
            }
            dependencies.add(new Dependency(source, LOCATION));
        }
        for (SemanticRecord input : inputs) {
            dependencies.add(new Dependency(input, SEMANTIC));
            if (!input.basis().dependencies().isEmpty() || !input.basis().rules().isEmpty()) {
                dependencies.add(new Dependency(input, BASIS));
            }
        }
        return new Basis(sources.stream().map(SemanticRecord::id).toList(), dependencies, rules);
    }

    public Map<String, ?> projection() {
        return Map.of("source_evidence_ids", evidence, "dependencies", dependencies.stream()
                .map(Dependency::tuple).toList(), "rules", rules);
    }
}
