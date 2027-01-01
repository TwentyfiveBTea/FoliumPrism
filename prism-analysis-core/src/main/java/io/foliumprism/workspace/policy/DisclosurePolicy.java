package io.foliumprism.workspace.policy;

import java.util.regex.Pattern;

/**
 * 最小披露策略。只检查字段名和获准的映射属性，不返回受限值
 * 不从自由文本、注释或异常消息中截取片段
 */
public final class DisclosurePolicy {

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)password|passwd|pwd|secret|token|credential|authorization|cookie|"
                    + "user[-_. ]?name|(?:api|access|private)[-_. ]?key");

    private static final Pattern PRIVATE_FIELD = Pattern.compile(
            "(?i)host|address|forwarded|origin|referer|phone|mobile|email|mailbox|real[-_.]?name|session|bearer");
    private static final Pattern COMPARISON = Pattern.compile("!?[A-Za-z0-9_.-]+(?:!?=[A-Za-z0-9_-]+)?");
    private static final Pattern PRIVATE_NUMBER = Pattern.compile("[0-9]{7}|(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");

    private DisclosurePolicy() {}

    /**
     * 判断字段名或配置文件名是否包含敏感标识
     */
    public static boolean sensitive(String key) {
        return SENSITIVE.matcher(key).find();
    }

    /**
     * 仅允许静态路由属性。参数和请求头只比较简单标记，不公开地址、个人信息或自由文本
     * 动态表达式由调用方丢弃原值并保留未知状态
     */
    public static boolean restrictedMapping(String key, String value) {
        if (sensitive(value) || value.contains("://") || PRIVATE_NUMBER.matcher(value).find()) {
            return true;
        }
        return switch (key) {
            case "path", "value", "consumes", "produces", "method" -> false;
            case "params", "headers" -> PRIVATE_FIELD.matcher(value).find()
                    || !value.contains("${") && !value.contains("#{") && !COMPARISON.matcher(value).matches();
            default -> true;
        };
    }

    /**
     * 根据字段名返回遮蔽或省略标记，不接收字段原值
     */
    public static String field(String key) {
        return sensitive(key) ? "***" : "已省略";
    }
}
