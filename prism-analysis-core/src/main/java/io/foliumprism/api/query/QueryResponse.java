package io.foliumprism.api.query;

import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.identity.CanonicalJson;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 查询的只读交付值。顶层状态独立于记录判定，响应预算按完整规范 JSON 加行末 LF 计量
 * 对内嵌列表、允许空值的字段与嵌套对象一并封闭，保证交付后无法改变游标或判定
 */
public final class QueryResponse {

    private final QueryStatus status;
    private final Map<String, Object> fields;

    public QueryResponse(QueryStatus status, Map<String, ?> fields) {
        this.status = Objects.requireNonNull(status);
        if (!status.name().equals(fields.get("status"))) {
            throw new IllegalArgumentException("查询状态不一致");
        }
        this.fields = copy(fields);
    }

    public QueryStatus status() {
        return status;
    }

    public Map<String, Object> fields() {
        return fields;
    }

    public byte[] bytes() {
        return CanonicalJson.bytes(fields);
    }

    private static Map<String, Object> copy(Map<?, ?> input) {
        Map<String, Object> output = new LinkedHashMap<>();
        input.forEach((key, value) -> output.put((String) key, freeze(value)));
        return Collections.unmodifiableMap(output);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            return copy(map);
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            list.forEach(item -> result.add(freeze(item)));
            return Collections.unmodifiableList(result);
        }
        if (value == null || value instanceof Boolean || value instanceof String
                || value instanceof Integer || value instanceof Long) {
            return value;
        }
        throw new IllegalArgumentException("查询结果含非规范字段");
    }

    @Override
    public String toString() {
        return "QueryResponse[status=" + status + "]";
    }
}
