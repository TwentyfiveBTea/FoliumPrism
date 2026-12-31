package io.foliumprism.model.entity;

import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 带直接来源的匹配条件。生产方只提供获准的比较值
 * 受限值按未知处理，不能删除整项条件
 */
public record Condition(String dimension, String operator, String value, boolean known, String evidenceId) {

    private static final Pattern DIMENSION = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]*");
    private static final Pattern OPERATOR = Pattern.compile("[A-Za-z][A-Za-z0-9_]*|!?=|==|!");
    private static final Pattern OPERAND = Pattern.compile("[\\p{L}\\p{N}_.*+/=~-]+");

    public Condition {
        if (!DIMENSION.matcher(dimension).matches() || !OPERATOR.matcher(operator).matches()
                || evidenceId.isBlank()) {
            throw new IllegalArgumentException("条件维度、运算符或证据无效");
        }
        if (!known || value == null || DisclosurePolicy.sensitive(dimension)
                || DisclosurePolicy.sensitive(value) || !OPERAND.matcher(value).matches() || value.contains("//")) {
            value = null;
            known = false;
        }
    }

    /**
     * 未知操作数保留显式空位，与已知操作数使用相同的证据位置
     */
    public List<?> tuple() {
        return Collections.unmodifiableList(Arrays.asList(dimension, operator, value, known, evidenceId));
    }

    @Override
    public String toString() {
        return "条件操作数已省略";
    }
}
