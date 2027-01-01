package io.foliumprism.execution.protocol;

import java.io.IOException;
import java.util.BitSet;

/**
 * 宿主只核对已报告的名称、括号和词法归属。用一份临时索引跳过注释、字符和字符串，
 * 不解析类型或重新选择重载。所有下标均对应未经改写的原始 UTF-16 文本
 */
final class JavaPositions {

    private final String text;
    private final int[] pairs;
    private final BitSet literals = new BitSet();
    private final BitSet ignored = new BitSet();

    JavaPositions(String text) {
        this.text = text;
        pairs = new int[text.length()];
        int top = -1;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '/' && text.startsWith("//", i)) {
                int end = i + 2;
                while (end < text.length() && "\r\n".indexOf(text.charAt(end)) < 0) {
                    end++;
                }
                ignored.set(i, end);
                i = end - 1;
            } else if (ch == '/' && text.startsWith("/*", i)) {
                int close = text.indexOf("*/", i + 2);
                int end = close < 0 ? text.length() : close + 2;
                ignored.set(i, end);
                i = end - 1;
            } else if (ch == '\'' || ch == '"') {
                literals.set(i);
                int end = quoted(i);
                ignored.set(i, end);
                i = end - 1;
            } else if (ch == '(' || ch == '{') {
                // 未闭合时借用配对数组保存栈顶，闭合后改为双向下标
                pairs[i] = top;
                top = i;
            } else if (top >= 0 && (ch == ')' && text.charAt(top) == '(' || ch == '}' && text.charAt(top) == '{')) {
                int open = top;
                top = pairs[open];
                pairs[open] = i;
                pairs[i] = open;
            } else {
                // 非括号位置复用同一索引，记录名称实际所在的最内层括号，避免逐个方法回扫
                pairs[i] = top;
            }
        }
    }

    String text() {
        return text;
    }

    int next(int index) {
        while (index < text.length() && (Character.isWhitespace(text.charAt(index))
                || ignored.get(index) && !literals.get(index))) {
            index++;
        }
        return index;
    }

    int tokenEnd(int index) throws IOException {
        if (index >= text.length()) {
            throw new IOException();
        }
        if (literals.get(index)) {
            return quoted(index);
        }
        int end = index;
        while (end < text.length() && Character.isJavaIdentifierPart(text.codePointAt(end))) {
            end += Character.charCount(text.codePointAt(end));
        }
        return Math.max(index + 1, end);
    }

    int close(int index) throws IOException {
        if (index >= text.length() || pairs[index] <= index) {
            throw new IOException();
        }
        return pairs[index];
    }

    private int quoted(int start) {
        String quote = text.startsWith("\"\"\"", start) ? "\"\"\"" : text.substring(start, start + 1);
        for (int i = start + quote.length(); i < text.length(); i++) {
            if (text.charAt(i) == '\\') {
                i++;
            } else if (text.startsWith(quote, i)) {
                return i + quote.length();
            }
        }
        return text.length();
    }

    private int skip(int index, int direction) {
        while (index >= 0 && index < text.length()
                && (ignored.get(index) || Character.isWhitespace(text.charAt(index)))) {
            index += direction;
        }
        return index;
    }

    /**
     * 核验接口声明的关键字，排除同名类和注解类型
     */
    void requireInterface(int nameStart) throws IOException {
        if (!isInterface(nameStart)) {
            throw new IOException();
        }
    }

    boolean isInterface(int nameStart) throws IOException {
        int end = skip(nameStart - 1, -1) + 1;
        int begin = end - "interface".length();
        if (begin < 0 || !text.startsWith("interface", begin)) {
            return false;
        }
        name("interface", begin, end);
        int previous = skip(begin - 1, -1);
        return previous < 0 || text.charAt(previous) != '@';
    }

    /**
     * 跳过记录参数表和类型注解参数中的花括号。类型体必须闭合，且在当前声明内开始
     */
    int typeBody(int nameEnd) throws IOException {
        for (int i = nameEnd; i < text.length(); i++) {
            if (ignored.get(i)) {
                continue;
            }
            char token = text.charAt(i);
            if (token == '(') {
                i = close(i);
            } else if (token == '{') {
                close(i);
                return i;
            } else if (token == ';' || token == '}') {
                break;
            }
        }
        throw new IOException();
    }

    int enclosure(int nameStart) {
        return pairs[nameStart];
    }

    void name(String name, int start, int end) throws IOException {
        if (start < 0 || end > text.length() || end - start != name.length() || !text.startsWith(name, start)
                || ignored.get(start) || start > 0 && Character.isJavaIdentifierPart(text.codePointBefore(start))
                || end < text.length() && Character.isJavaIdentifierPart(text.codePointAt(end))) {
            throw new IOException();
        }
    }

    /**
     * 方法体只能跟在本声明参数表及可选的异常声明之后。无方法体的声明不能充当调用方
     */
    int body(int nameEnd, int headerEnd, boolean constructor) throws IOException {
        int next = skip(nameEnd, 1);
        if (next < text.length() && text.charAt(next) == '(' && pairs[next] > next) {
            next = pairs[next] + 1;
            if (!constructor && headerEnd < next) {
                throw new IOException();
            }
        } else if (!constructor) {
            throw new IOException();
        }
        boolean annotationDefault = false;
        for (int i = next; i < text.length(); i++) {
            if (!ignored.get(i)) {
                char c = text.charAt(i);
                // 注解成员默认数组及 throws 类型注解中的花括号都不引入方法体
                if (text.startsWith("default", i) && !Character.isJavaIdentifierPart(text.codePointBefore(i))
                        && (i + 7 == text.length() || !Character.isJavaIdentifierPart(text.codePointAt(i + 7)))) {
                    annotationDefault = true;
                }
                if ((c == '(' || annotationDefault && c == '{') && pairs[i] > i) {
                    i = pairs[i];
                    continue;
                }
                if (c == '{') {
                    if (headerEnd > i) {
                        throw new IOException();
                    }
                    return i;
                }
                if (c == ';' && headerEnd > i + 1) {
                    throw new IOException();
                }
                if (c == ';' || c == '}') {
                    break;
                }
            }
        }
        return -1;
    }

    /**
     * 验证完整调用的词法边界。跳过包裹表达式的圆括号，按参数表逆向核对方法名或构造类型名
     * 方法引用只验证双冒号与名称，绑定仍须由语言进程给出
     */
    void call(int body, int start, int end, String method, boolean reference) throws IOException {
        if (body < 0 || start <= body || end > pairs[body] || end <= start
                || Character.isWhitespace(text.charAt(start))) {
            throw new IOException();
        }
        int previous = skip(start - 1, -1);
        if (previous >= 0 && text.charAt(previous) == '.'
                || Character.isJavaIdentifierPart(text.codePointAt(start))
                && Character.isJavaIdentifierPart(text.codePointBefore(start))) {
            throw new IOException();
        }
        while (text.charAt(start) == '(' && pairs[start] == end - 1) {
            start = skip(start + 1, 1);
            end = skip(end - 2, -1) + 1;
            if (start >= end) {
                throw new IOException();
            }
        }
        int last = end - 1;
        if (!reference) {
            if (text.charAt(last) != ')' || pairs[last] <= start) {
                throw new IOException();
            }
            last = skip(pairs[last] - 1, -1);
            // 构造调用的实参表前可以带多层类型参数或菱形语法
            if (last >= start && text.charAt(last) == '>') {
                int depth = 1;
                while (last > start && depth > 0) {
                    last = skip(last - 1, -1);
                    if (last < start) {
                        throw new IOException();
                    }
                    char token = text.charAt(last);
                    if (token == '<') {
                        depth--;
                    } else if (token == '>') {
                        depth++;
                    }
                }
                last = skip(last - 1, -1);
            }
        }
        int first = last + 1 - method.length();
        if (first < start || reference && text.lastIndexOf("::", first) < start) {
            throw new IOException();
        }
        name(method, first, last + 1);
    }
}
