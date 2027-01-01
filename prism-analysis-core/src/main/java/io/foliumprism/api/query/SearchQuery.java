package io.foliumprism.api.query;

import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 只按保存值精确匹配。空引用表示未指定，多个条件求交，记录标识独占一种查询方式
 */
public record SearchQuery(String id, String kind, String service, String path, String signature)
        implements QueryRequest {

    private static final Pattern ID = Pattern.compile("[a-z_]+_[0-9a-f]{64}");
    private static final Set<String> DISABLED = Set.of("BEAN", "SPRING_BEAN", "INJECTION", "MYBATIS",
            "DATA_ACCESS", "PAGE", "INTERACTION", "VUE_ROUTE", "SQL");
    private static final int MAX_CONDITION_BYTES = 128 * 1024;

    public SearchQuery {
        boolean filtered = kind != null || service != null || path != null || signature != null;
        if (filtered == (id != null)) {
            throw new IllegalArgumentException("指定一个记录标识或至少一项查找条件");
        }
        if (id != null) {
            recordType(id);
        }
        if (kind != null) {
            if (DISABLED.contains(kind)) {
                throw new QueryException(QueryStatus.UNSUPPORTED);
            }
            if (Arrays.stream(RecordType.values()).noneMatch(value -> value.name().equals(kind))
                    && Arrays.stream(EntityKind.values()).noneMatch(value -> value.name().equals(kind))) {
                throw new IllegalArgumentException("无效的检索类型");
            }
        }
        for (String value : new String[]{service, path, signature}) {
            if (value != null && (value.isBlank() || value.length() > MAX_CONDITION_BYTES
                    || value.getBytes(StandardCharsets.UTF_8).length > MAX_CONDITION_BYTES
                    || value.codePoints().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("无效的精确检索条件");
            }
        }
    }

    public static SearchQuery byId(String id) {
        return new SearchQuery(id, null, null, null, null);
    }

    public static SearchQuery byKind(String kind) {
        return new SearchQuery(null, kind, null, null, null);
    }

    public static RecordType recordType(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("无效的记录标识");
        }
        String prefix = id.substring(0, id.lastIndexOf('_'));
        return Arrays.stream(RecordType.values()).filter(type -> type.name().equalsIgnoreCase(prefix))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("无效的记录类型"));
    }

    @Override
    public String toString() {
        return "精确检索条件已省略";
    }
}
