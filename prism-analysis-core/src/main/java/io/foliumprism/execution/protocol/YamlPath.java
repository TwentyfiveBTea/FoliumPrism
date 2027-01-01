package io.foliumprism.execution.protocol;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按已报告声明的原文顺序核对 YAML 父键。只跟踪缩进、行内容器边界和允许的父键，
 * 不构造配置对象，不展开其他字段。每行及其中的行内映射都只向前扫描
 */
final class YamlPath {

    private static final int MAX_DEPTH = 16;
    private static final String FOREIGN = "-";
    private static final Pattern PARENT = Pattern.compile(
            "[ \\t]*(?:\\?[ \\t]+)?(['\"]?)(spring|spring\\.application|application)\\1[ \\t]*:[ \\t]*(?:#.*)?");

    private static final Pattern EXPLICIT = Pattern.compile(
            "\\?[ \\t]+(['\"]?)(spring|spring\\.application|application)\\1[ \\t]*(?:#.*)?");

    private record Block(int indent, String key) {}

    private final ArrayDeque<Block> blocks = new ArrayDeque<>();
    private final ArrayDeque<String> inline = new ArrayDeque<>();
    private Block pending;
    private int line;
    private int cursor;
    private int item;

    /**
     * 同层声明共用外层路径，遇到新的块或行内父项时立即切换，未知父项不可省略
     */
    String qualified(String text, int from, int start, String key) throws IOException {
        if (cursor == 0 && text.startsWith("\uFEFF")) {
            line = 1;
            cursor = 1;
            item = 1;
        }
        for (int i = cursor; i < from; i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n') {
                recordBlock(text, i);
                line = i + 1;
                cursor = line;
                item = line;
                inline.clear();
            }
        }
        if (cursor == line) {
            unwind(skipSpace(text, line, start) - line);
        }
        if (from > line) {
            scanInline(text, from);
        }
        require(item == from);
        cursor = from;
        StringBuilder path = new StringBuilder();
        for (Block block : blocks) {
            path.append(block.key()).append('.');
        }
        for (String parent : inline) {
            if (!parent.isEmpty()) {
                path.append(parent).append('.');
            }
        }
        return path.append(key).toString();
    }

    private void recordBlock(String text, int end) throws IOException {
        int first = skipSpace(text, line, end);
        if (first == end || text.charAt(first) == '#') {
            return;
        }
        if (first == line && text.startsWith("---", first)
                && (first + 3 == end || Character.isWhitespace(text.charAt(first + 3)))) {
            blocks.clear();
            pending = null;
            return;
        }
        int indent = first - line;
        unwind(indent);
        // 无关父项下的任意缩进都不能形成目标路径，尤其不能把块标量正文当作嵌套映射
        if (!blocks.isEmpty() && FOREIGN.equals(blocks.getLast().key())) {
            pending = null;
            return;
        }
        require(blocks.size() < MAX_DEPTH);
        blocks.addLast(new Block(indent, parent(text, first, end)));
        Matcher explicit = EXPLICIT.matcher(text).region(first, end);
        pending = explicit.matches() ? new Block(indent, explicit.group(2)) : null;
    }

    private void unwind(int indent) {
        while (!blocks.isEmpty() && blocks.getLast().indent() >= indent) {
            blocks.removeLast();
        }
    }

    private static int skipSpace(String text, int index, int end) {
        while (index < end && (text.charAt(index) == ' ' || text.charAt(index) == '\t')) {
            index++;
        }
        return index;
    }

    /**
     * 显式块键的冒号可以独占下一行，必须与前一个显式键同级且中间仅有空行或注释
     */
    private String parent(String text, int start, int end) {
        if (pending != null && pending.indent() == start - line && start < end && text.charAt(start) == ':') {
            int next = skipSpace(text, start + 1, end);
            if (next == end || text.charAt(next) == '#') {
                return pending.key();
            }
        }
        Matcher matcher = PARENT.matcher(text).region(start, end);
        return matcher.matches() ? matcher.group(2) : FOREIGN;
    }

    /**
     * 行内声明只能出现在映射起点或同层逗号之后。跳过带引号的同级值，序列不会产生服务名
     */
    private void scanInline(String text, int end) throws IOException {
        char quote = 0;
        boolean tokenStart = true;
        for (int i = cursor; i < end; i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (quote == '"' && c == '\\') {
                    i++;
                } else if (c == quote) {
                    if (quote == '\'' && i + 1 < end && text.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (tokenStart && (c == '"' || c == '\'')) {
                quote = c;
            } else if (c == '{' || c == '[') {
                require(inline.size() < MAX_DEPTH);
                int first = skipSpace(text, item, i);
                boolean root = inline.isEmpty() && (first == i
                        || text.startsWith("---", first) && first + 3 <= i && skipSpace(text, first + 3, i) == i);
                inline.addLast(c == '[' ? FOREIGN : root ? "" : parent(text, first, i));
                item = i + 1;
            } else if (c == '}' || c == ']') {
                require(!inline.isEmpty());
                inline.removeLast();
            } else if (c == ',') {
                item = i + 1;
            } else if (c == '#' && (i == line || Character.isWhitespace(text.charAt(i - 1)))) {
                throw new IOException();
            }
            if (c != ' ' && c != '\t') {
                tokenStart = ":,{[".indexOf(c) >= 0 || tokenStart && c == '?';
            }
        }
        require(quote == 0 && !inline.isEmpty());
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException();
        }
    }
}
