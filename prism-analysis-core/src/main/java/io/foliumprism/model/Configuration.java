package io.foliumprism.model;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.workspace.enums.ProjectionState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 首版只接收获准投影的服务名。未确定或受限时不保存原值或其摘要
 */
public record Configuration(String serviceId, String fileId, int ordinal, ProjectionState state,
                            String publicValue, List<String> overriddenIds, String bindingRepoKey) implements Fact {

    private static final String SERVICE_NAME = "spring.application.name";

    public Configuration(String serviceId, String fileId, int ordinal, ProjectionState state,
                         String publicValue, List<String> overriddenIds) {
        this(serviceId, fileId, ordinal, state, publicValue, overriddenIds, null);
    }

    /**
     * 仅记录明确核准的逻辑选择，人工绑定没有配置文件位置
     */
    public static Configuration binding(String serviceId, String repoKey, String name) {
        return new Configuration(serviceId, null, 0, ProjectionState.KNOWN, name, List.of(), repoKey);
    }

    public Configuration {
        if ((fileId == null) == (bindingRepoKey == null)
                || bindingRepoKey != null && (state != ProjectionState.KNOWN || ordinal != 0)) {
            throw new IllegalArgumentException("配置必须具有唯一的文件或人工来源");
        }
        if (ordinal < 0 || (state == ProjectionState.KNOWN
                ? publicValue == null || !Service.NAME.matcher(publicValue).matches() : publicValue != null)) {
            throw new IllegalArgumentException("配置投影状态与公开值不符");
        }
        overriddenIds = CanonicalJson.sortedUnique(overriddenIds);
    }

    private List<String> origin() {
        return fileId == null ? List.of("BINDING", bindingRepoKey) : List.of("FILE", fileId);
    }

    @Override
    public RecordType type() {
        return RecordType.CONFIG;
    }

    @Override
    public List<?> key() {
        return List.of(serviceId, SERVICE_NAME, origin(), ordinal);
    }

    @Override
    public Map<String, ?> data() {
        Map<String, Object> fields = new HashMap<>(Map.of("service_id", serviceId, "key", SERVICE_NAME,
                "origin_key", origin(), "ordinal", ordinal, "state", state.name(),
                "overridden_ids", overriddenIds));
        if (publicValue != null) {
            fields.put("public_value", publicValue);
        }
        return Map.copyOf(fields);
    }
}
