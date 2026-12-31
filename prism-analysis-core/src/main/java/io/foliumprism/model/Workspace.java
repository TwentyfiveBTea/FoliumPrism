package io.foliumprism.model;

import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;

/**
 * 使用外层工作区身份，显示名变化仅影响语义修订
 */
public record Workspace(String name) implements Fact {

    public Workspace {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("工作区名必须为公开逻辑名称");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.WORKSPACE;
    }

    @Override
    public List<?> key() {
        return List.of();
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("name", name);
    }
}
