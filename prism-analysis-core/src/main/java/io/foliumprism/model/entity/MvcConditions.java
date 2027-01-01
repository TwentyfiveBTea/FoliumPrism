package io.foliumprism.model.entity;

import io.foliumprism.model.entity.MvcMapping.Attribute;
import io.foliumprism.model.entity.MvcMapping.Input;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 读取直接映射中的请求限制。各项引用声明它的属性，不读取请求或运行环境
 */
final class MvcConditions {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern MEDIA = Pattern.compile("[A-Za-z0-9.+_-]+/[*A-Za-z0-9.+_-]+|[*]/[*]");

    private MvcConditions() {}

    /**
     * 类和方法的请求头、参数共同生效，方法级媒体条件按维度覆盖类级同类声明
     */
    static List<Condition> combine(Input type, Input method) {
        boolean consumes = method.attributes().stream().anyMatch(item -> "consumes".equals(item.key()));
        boolean produces = method.attributes().stream().anyMatch(item -> "produces".equals(item.key()));
        List<Condition> conditions = new ArrayList<>();
        for (Input input : type == null ? List.of(method) : List.of(type, method)) {
            for (Attribute item : input.attributes()) {
                switch (item.key()) {
                    case "params" -> conditions.add(expression("PARAM", item));
                    case "headers" -> conditions.add(expression("HEADER", item));
                    case "consumes" -> {
                        if (input == method || !consumes) {
                            conditions.add(media("CONSUMES", item));
                        }
                    }
                    case "produces" -> {
                        if (input == method || !produces) {
                            conditions.add(media("PRODUCES", item));
                        }
                    }
                }
            }
        }
        return List.copyOf(conditions);
    }

    /**
     * 保留存在、不存在、等于和不等于，比较值从第一个等号之后原样取得
     */
    private static Condition expression(String dimension, Attribute item) {
        String value = item.value();
        String reason = item.unknownReason();
        if (reason != null) {
            return new Condition(dimension, reason, null, false, item.evidenceId());
        }
        int equals = value.indexOf('=');
        boolean negated = equals < 0 ? value.startsWith("!") : equals > 0 && value.charAt(equals - 1) == '!';
        String name = equals < 0 ? value.substring(negated ? 1 : 0) : value.substring(0, negated ? equals - 1 : equals);
        if (!NAME.matcher(name).matches()) {
            return new Condition(dimension, "UNSUPPORTED", null, false, item.evidenceId());
        }
        String operator = equals < 0 ? (negated ? "ABSENT" : "PRESENT") : (negated ? "!=" : "=");
        String operand = equals < 0 ? name : value.substring(equals + 1);
        return new Condition(dimension + "." + name, operator, operand, true, item.evidenceId());
    }

    private static Condition media(String dimension, Attribute item) {
        String value = item.value();
        String reason = item.unknownReason();
        if (reason != null) {
            return new Condition(dimension, reason, null, false, item.evidenceId());
        }
        boolean negated = value.startsWith("!");
        String operand = negated ? value.substring(1) : value;
        return new Condition(dimension, negated ? "!=" : "=", operand, MEDIA.matcher(operand).matches(),
                item.evidenceId());
    }
}
