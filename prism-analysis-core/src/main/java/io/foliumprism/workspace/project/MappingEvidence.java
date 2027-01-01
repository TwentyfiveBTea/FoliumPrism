package io.foliumprism.workspace.project;

import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.entity.MvcMapping;
import io.foliumprism.model.entity.MvcMapping.Input;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Attribute;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 共享客户端与控制器的映射取证。FeignClient 的 value 表示服务名，仅 path 参与路径组合
 */
record MappingEvidence(Runnable check, Consumer<SemanticRecord> add) {

    /**
     * 导入、注解和公共条件由各展开项共享，路径属性仅引用该项对应的值和常量来源
     */
    record Mapping(Input input, List<SemanticRecord> common, List<List<SemanticRecord>> paths) {

        List<SemanticRecord> evidence(int pathIndex) {
            if (paths.isEmpty()) {
                return common;
            }
            List<SemanticRecord> selected = new ArrayList<>(common);
            selected.addAll(paths.get(pathIndex));
            return selected;
        }
    }

    /**
     * 在符号下按注解及属性顺序定位。角色和序号不依赖原文坐标
     */
    Mapping locate(SemanticRecord owner, Annotation annotation) {
        return locate(owner.version(), owner.id(), annotation);
    }

    Mapping locate(ModelVersion version, String owner, Annotation annotation) {
        int index = annotation.ordinal();
        boolean client = "FeignClient".equals(annotation.name());
        String role = client ? "feign." : "mvc.";
        List<SemanticRecord> evidence = new ArrayList<>();
        String id = evidence(version, owner, annotation.location(), role + "annotation", index, evidence);
        if (annotation.imported() != null) {
            evidence(version, owner, annotation.imported(), role + "import", index, evidence);
        }
        List<MvcMapping.Attribute> attributes = new ArrayList<>();
        List<List<SemanticRecord>> paths = new ArrayList<>();
        int ordinal = 0;
        int valueIndex = 0;
        int pathIndex = 0;
        for (Attribute item : annotation.attributes()) {
            check.run();
            int path = switch (item.key()) {
                case "value" -> client ? -1 : valueIndex++;
                case "path" -> client ? -1 : pathIndex++;
                default -> -1;
            };
            if (path == paths.size()) {
                paths.add(new ArrayList<>());
            }
            List<SemanticRecord> sources = path < 0 ? evidence : paths.get(path);
            String value = evidence(version, owner, item.location(), role + "attribute." + index, ordinal, sources);
            int position = 0;
            for (Location location : item.sources()) {
                // 直接字面量的使用处与取值处重合，只登记一次
                if (!location.range().equals(item.location().range())) {
                    evidence(version, owner, location, role + "source." + index + "." + ordinal, position++, sources);
                }
            }
            if (!client || item.key().equals("path")) {
                attributes.add(new MvcMapping.Attribute(item.key(), item.value(), value, item.restricted()));
            }
            ordinal++;
        }
        if (client && attributes.size() > 1) {
            // Feign 的 path 为单值，重复声明不能当作多个合法前缀展开
            attributes = List.of(new MvcMapping.Attribute("path", null, id));
        }
        Input input = new Input(annotation.name(), attributes, id);
        if (paths.size() > 1 && MvcMapping.prefixes(input).size() == 1) {
            // 别名冲突或未解时保留两侧全部取值证据
            paths.forEach(evidence::addAll);
            paths.clear();
        }
        return new Mapping(input, evidence, paths);
    }

    private String evidence(ModelVersion version, String owner, Location location, String role, int ordinal,
                            List<SemanticRecord> evidence) {
        SemanticRecord source = version.record(location.evidence(owner, role, ordinal));
        add.accept(source);
        evidence.add(source);
        return source.id();
    }
}
