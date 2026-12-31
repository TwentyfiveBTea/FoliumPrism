package io.foliumprism.model;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;

/**
 * 首版固定为一个 Java 生产源集，源根只使用已授权的仓内相对路径
 */
public record SourceModule(String repositoryId, String moduleKey, List<String> sourceRoots) implements Fact {

    public SourceModule {
        sourceRoots = CanonicalJson.sortedUnique(sourceRoots);
        if (sourceRoots.isEmpty() || !sourceRoots.stream().allMatch(StableIds::relative)) {
            throw new IllegalArgumentException("源根必须为仓内相对路径");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.MODULE;
    }

    @Override
    public List<?> key() {
        return List.of(repositoryId, moduleKey, "main");
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("repository_id", repositoryId, "module_key", moduleKey, "source_set", "main",
                "language", "JAVA", "source_roots", sourceRoots);
    }
}
