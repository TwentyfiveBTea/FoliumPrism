package io.foliumprism.model.entity;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.entity.enums.MethodMode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 未限定与无法求值都不提供方法名，但两种模式的匹配含义不同
 */
public record HttpMethods(MethodMode mode, List<String> values) {

    private static final Pattern METHOD = Pattern.compile("(?!ANY$|UNKNOWN$)[A-Z][A-Z0-9_-]*");

    public HttpMethods {
        Objects.requireNonNull(mode);
        boolean hasMethods = !values.isEmpty();
        if ((mode == MethodMode.SET) != hasMethods
                || values.stream().anyMatch(value -> !METHOD.matcher(value).matches())) {
            throw new IllegalArgumentException("请求方法与模式不符");
        }
        values = CanonicalJson.sortedUnique(values);
    }

    public static HttpMethods of(String... values) {
        return new HttpMethods(MethodMode.SET, List.of(values));
    }

    public static HttpMethods any() {
        return new HttpMethods(MethodMode.ANY, List.of());
    }

    public static HttpMethods unknown() {
        return new HttpMethods(MethodMode.UNKNOWN, List.of());
    }

    Map<String, ?> data() {
        return Map.of("mode", mode.name(), "values", values);
    }
}
