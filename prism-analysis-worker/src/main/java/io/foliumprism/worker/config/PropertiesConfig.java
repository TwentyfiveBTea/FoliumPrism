package io.foliumprism.worker.config;

import java.util.HashSet;
import java.util.Set;

/**
 * 按物理行提取受限 properties 中的直接服务名声明，保留原文中的 UTF-16 区间
 * 仅接受键上的点转义，值保留尾部空白及行内注释符号
 */
final class PropertiesConfig {

    private PropertiesConfig() {}

    static void parse(ConfigSource source) {
        String text = source.text();
        source.depth(1);
        Set<String> otherKeys = new HashSet<>();
        int start = text.startsWith("\uFEFF") ? 1 : 0;
        while (start < text.length()) {
            source.check();
            int end = start;
            while (end < text.length() && text.charAt(end) != '\r' && text.charAt(end) != '\n') {
                end++;
            }
            parseLine(source, otherKeys, skipSpace(text, start, end), end);
            start = end + (text.startsWith("\r\n", end) ? 2 : 1);
        }
    }

    /**
     * 保持原文区间，点转义只作用于键匹配。拒绝续行以免把下一行的值误读为新声明
     */
    private static void parseLine(ConfigSource source, Set<String> otherKeys, int start, int end) {
        String text = source.text();
        if (start == end) {
            return;
        }
        if (text.charAt(start) == '#' || text.charAt(start) == '!') {
            if (text.startsWith("---", start + 1) && skipSpace(text, start + 4, end) == end) {
                throw source.reject("OVERLAY");
            }
            return;
        }
        int separator = start;
        while (separator < end && !space(text.charAt(separator)) && !delimiter(text.charAt(separator))) {
            separator++;
        }
        String raw = text.substring(start, separator);
        source.key(raw);
        String key = raw.replace("\\.", ".");
        if (key.isEmpty()) {
            throw source.reject("INVALID");
        }
        if (key.indexOf('\\') >= 0) {
            throw source.reject("UNSUPPORTED");
        }
        if (ConfigSource.isOverlay(key)) {
            throw source.reject("OVERLAY");
        }
        int valueStart = skipSpace(text, separator, end);
        if (valueStart < end && delimiter(text.charAt(valueStart))) {
            valueStart = skipSpace(text, valueStart + 1, end);
        }
        String value = text.substring(valueStart, end);
        source.scalar(value);
        if (ConfigSource.NAME.equals(key)) {
            if (value.indexOf('\\') >= 0) {
                throw source.reject("UNSUPPORTED");
            }
            source.value(value, start, end);
        } else {
            checkOrdinaryValue(source, value);
            if (!otherKeys.add(key)) {
                throw source.reject("DUPLICATE");
            }
        }
    }

    /**
     * 无关值无需解码，只校验 Unicode 转义和可能吞掉下一行键的续行符
     */
    private static void checkOrdinaryValue(ConfigSource source, String value) {
        for (int index = 0; index < value.length(); index++) {
            if (value.charAt(index) != '\\') {
                continue;
            }
            if (++index == value.length()) {
                throw source.reject("UNSUPPORTED");
            }
            if (value.charAt(index) == 'u') {
                for (int digit = 0; digit < 4; digit++) {
                    if (++index == value.length() || "0123456789abcdefABCDEF".indexOf(value.charAt(index)) < 0) {
                        throw source.reject("INVALID");
                    }
                }
            }
        }
    }

    private static int skipSpace(String text, int start, int end) {
        while (start < end && space(text.charAt(start))) {
            start++;
        }
        return start;
    }

    private static boolean space(char c) {
        return c == ' ' || c == '\t' || c == '\f';
    }

    private static boolean delimiter(char c) {
        return c == '=' || c == ':';
    }
}
