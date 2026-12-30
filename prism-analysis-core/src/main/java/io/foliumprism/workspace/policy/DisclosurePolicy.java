package io.foliumprism.workspace.policy;

import java.util.regex.Pattern;

/**
 * 最小披露策略。只接收字段名，敏感值统一遮蔽，尚未获准的其他值一律省略。
 * 不从自由文本、注释或异常消息中截取片段。
 */
public final class DisclosurePolicy {

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)password|passwd|pwd|secret|token|credential|authorization|cookie|"
                    + "user[-_. ]?name|(?:api|access|private)[-_. ]?key");

    private DisclosurePolicy() {}

    /**
     * 判断字段名或配置文件名是否包含敏感标识。
     */
    public static boolean sensitive(String key) {
        return SENSITIVE.matcher(key).find();
    }

    /**
     * 根据字段名返回遮蔽或省略标记，不接收字段原值。
     */
    public static String field(String key) {
        return sensitive(key) ? "***" : "已省略";
    }
}
