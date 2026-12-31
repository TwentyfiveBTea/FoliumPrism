package io.foliumprism.model;

import io.foliumprism.identity.StableIds;
import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 不可变的语义事实。生产方只描述有序逻辑键和分离的语义、位置投影
 * 引用以逻辑标识连接，允许在组装前独立计算，完整性在同版图内复核
 */
public interface Fact {

    RecordType type();

    List<?> key();

    Map<String, ?> data();

    default Map<String, ?> location() {
        return Map.of();
    }

    default String id(UUID workspace) {
        return StableIds.logical(workspace, type().name(), key());
    }
}
