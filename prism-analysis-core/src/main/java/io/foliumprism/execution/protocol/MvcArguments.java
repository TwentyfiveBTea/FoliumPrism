package io.foliumprism.execution.protocol;

import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts.Attribute;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.execution.protocol.JavaReceipt.list;
import static io.foliumprism.execution.protocol.JavaReceipt.number;
import static io.foliumprism.execution.protocol.JavaReceipt.pair;
import static io.foliumprism.execution.protocol.JavaReceipt.require;
import static io.foliumprism.execution.protocol.JavaReceipt.text;

/**
 * 逐项比对注解参数与数组成员。只从已核验的原文位置读取字符串和枚举，不执行表达式
 */
final class MvcArguments {

    private static final int MAX_DEPTH = 64;
    private static final Set<String> CLIENT_KEYS = Set.of("name", "value", "contextId", "path", "url");
    private static final Set<String> KEYS = Set.of(
            "path", "value", "method", "params", "headers", "consumes", "produces");
    private static final Set<String> METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");
    private static final String METHOD = MvcReceipt.WEB + "RequestMethod";

    private final MvcReceipt receipt;
    private final JavaPositions positions;
    private final EvidenceSource evidence;
    private final String source;
    private final Map<String, Integer> fields = new HashMap<>();

    MvcArguments(MvcReceipt receipt, JavaPositions positions, EvidenceSource evidence, List<Declaration> declarations) {
        this.receipt = receipt;
        this.positions = positions;
        this.evidence = evidence;
        source = positions.text();
        for (Declaration declaration : declarations) {
            if (declaration.kind() == SymbolKind.FIELD) {
                int end = declaration.location().range().endUtf16();
                fields.merge(declaration.name(), end, (a, b) -> -1);
                String owner = declaration.owner();
                fields.merge(owner + "." + declaration.name(), end, (a, b) -> -1);
                if (owner.contains(".")) {
                    fields.merge(owner.substring(owner.lastIndexOf('.') + 1) + "." + declaration.name(), end,
                            (a, b) -> -1);
                }
            }
        }
    }

    /**
     * 依原文参数顺序消耗白名单帧。空数组也必须有对应记录，避免把缺帧误当作无约束
     */
    List<Attribute> read(int open, int close, List<?> attributes, boolean client) throws IOException {
        Set<String> accepted = client ? CLIENT_KEYS : KEYS;
        Iterator<?> frames = attributes.iterator();
        List<Attribute> result = new ArrayList<>();
        int i = positions.next(open + 1);
        while (i < close) {
            int name = positions.tokenEnd(i);
            int equal = positions.next(name);
            boolean named = source.startsWith("=", equal) && !source.startsWith("==", equal);
            String key = named ? source.substring(i, name) : "value";
            int start = named ? positions.next(equal + 1) : i;
            int end = expressionEnd(start, close);
            if (accepted.contains(key)) {
                if (!client && source.charAt(start) == '{' && positions.next(start + 1) < end - 1) {
                    int element = positions.next(start + 1);
                    while (element < end - 1) {
                        int limit = expressionEnd(element, end - 1);
                        accept(frames, key, element, limit, result, false);
                        element = advance(limit, end - 1);
                    }
                } else {
                    accept(frames, key, start, end, result, client);
                }
            }
            i = advance(end, close);
        }
        require(!frames.hasNext());
        return result;
    }

    private int advance(int end, int close) throws IOException {
        int next = positions.next(end);
        require(next == close || source.startsWith(",", next));
        return next == close ? close : positions.next(next + 1);
    }

    /**
     * 跳过平衡的括号和显式泛型调用的类型实参。动态调用只确定整体边界，不对其求值
     */
    private int expressionEnd(int start, int close) throws IOException {
        int end = start;
        int angles = 0;
        boolean dot = false;
        for (int i = start; i < close; i = positions.next(end)) {
            char token = source.charAt(i);
            if (token == ';' || token == ',' && angles == 0) {
                break;
            }
            if (token == '<' && (dot || angles > 0)) {
                angles++;
            } else if (token == '>' && angles > 0) {
                angles--;
            }
            dot = token == '.';
            end = "({".indexOf(source.charAt(i)) >= 0 ? positions.close(i) + 1 : positions.tokenEnd(i);
        }
        require(end > start && end <= close);
        return end;
    }

    private void accept(Iterator<?> frames, String key, int start, int end, List<Attribute> result, boolean client)
            throws IOException {
        require(frames.hasNext());
        List<?> frame = list(frames.next());
        require(frame.size() == 5 && key.equals(frame.getFirst()) && number(frame.get(1)) == start
                && number(frame.get(2)) == end);
        List<?> leaves = list(frame.getLast());
        List<Location> sources = new ArrayList<>();
        String value = null;
        switch (text(frame.get(3))) {
            case "EMPTY" -> {
                require(!client && leaves.isEmpty() && source.charAt(start) == '{' && positions.next(start + 1) == end - 1);
                return;
            }
            case "UNKNOWN" -> require(leaves.isEmpty());
            case "METHOD" -> {
                require(key.equals("method") && leaves.size() == 1);
                value = method(start, end, pair(leaves.getFirst()), sources);
            }
            case "STRING" -> {
                require(!key.equals("method") && !leaves.isEmpty() && leaves.size() <= MvcReceipt.MAX_LEAVES);
                List<List<Integer>> expected = new ArrayList<>();
                if (resolve(start, end, expected, 0)) {
                    require(leaves.equals(expected));
                    value = decode(expected, sources);
                }
            }
            default -> throw new IOException();
        }
        Location location = evidence.location(start, end);
        if (client && !key.equals("path")) {
            result.add(clientAttribute(key, value, location, sources));
            return;
        }
        boolean restricted = value != null && DisclosurePolicy.restrictedMapping(key, value);
        if (value != null && (value.contains("${") || value.contains("#{"))) {
            value = null;
        }
        result.add(new Attribute(key, restricted ? null : value, location, sources, restricted));
    }

    /**
     * 直连只区分空值、未知表达式和明确非空三种状态。服务引用仅公开安全的键名，
     * 无论默认值能否解码都不将其用于寻址，原值及其摘要均不进入交付记录
     */
    private static Attribute clientAttribute(String key, String value, Location location, List<Location> sources) {
        if (value == null || value.isEmpty()) {
            return new Attribute(key, value, location, sources);
        }
        boolean dynamic = value.contains("${") || value.contains("#{");
        if (key.equals("url")) {
            return new Attribute(key, null, location, sources, !dynamic && !value.isBlank());
        }
        boolean placeholder = !key.equals("contextId") && value.startsWith("${") && value.endsWith("}");
        if (dynamic && !placeholder) {
            return new Attribute(key, null, location, sources);
        }
        if (placeholder) {
            int colon = value.indexOf(':');
            value = value.substring(2, colon < 0 ? value.length() - 1 : colon);
        }
        if (FileFingerprint.restriction(value) != null || DisclosurePolicy.restrictedMapping("value", value)) {
            return new Attribute(key, null, location, sources, true);
        }
        return new Attribute(key, placeholder ? "${" + value + "}" : value, location, sources);
    }

    private String method(int start, int end, List<?> span, List<Location> sources) throws IOException {
        while (source.charAt(start) == '(' && positions.close(start) == end - 1) {
            start = positions.next(start + 1);
            end = expressionEnd(start, end - 1);
        }
        int first = number(span.getFirst());
        require(first >= start && first < end && number(span.getLast()) == end);
        String name = source.substring(first, end);
        String full = receipt.compact(start, end);
        require(METHODS.contains(name));
        if (full.equals("RequestMethod." + name)) {
            sources.add(receipt.imported("RequestMethod", METHOD, false));
        } else if (full.equals(name)) {
            sources.add(receipt.imported(name, METHOD + "." + name, true));
        } else {
            require(full.equals(METHOD + "." + name));
        }
        return name;
    }

    /**
     * 由使用点反查同文件字段的初始化区间，无法唯一定位时保留未知。展开上限与语言端一致
     */
    private boolean resolve(int start, int end, List<List<Integer>> expected, int depth) throws IOException {
        if (depth >= MAX_DEPTH || expected.size() >= MvcReceipt.MAX_LEAVES) {
            return false;
        }
        int i = start;
        while (i < end) {
            if (source.charAt(i) == '"') {
                int last = positions.tokenEnd(i);
                require(last <= end && expected.size() < MvcReceipt.MAX_LEAVES);
                expected.add(List.of(i, last));
                i = positions.next(last);
            } else if (source.charAt(i) == '(') {
                int close = positions.close(i);
                if (!resolve(positions.next(i + 1), close, expected, depth + 1)) {
                    return false;
                }
                i = positions.next(close + 1);
            } else {
                int last = positions.tokenEnd(i);
                while (source.startsWith(".", positions.next(last))) {
                    last = positions.tokenEnd(positions.next(positions.next(last) + 1));
                }
                String ref = receipt.compact(i, last);
                int field = fields.getOrDefault(ref, fields.getOrDefault(ref.substring(ref.lastIndexOf('.') + 1), -1));
                if (field < 0 || !source.startsWith("=", positions.next(field))) {
                    return false;
                }
                int init = positions.next(positions.next(field) + 1);
                if (!resolve(init, expressionEnd(init, source.length()), expected, depth + 1)) {
                    return false;
                }
                i = positions.next(last);
            }
            if (i < end) {
                require(source.charAt(i) == '+');
                i = positions.next(i + 1);
            }
        }
        return true;
    }

    private String decode(List<List<Integer>> expected, List<Location> sources) throws IOException {
        StringBuilder value = new StringBuilder();
        for (List<Integer> span : expected) {
            int start = span.getFirst();
            int end = span.getLast();
            sources.add(evidence.location(start, end));
            try {
                value.append(source.substring(start + 1, end - 1).translateEscapes());
            } catch (IllegalArgumentException unsupported) {
                // Unicode 转义在 Java 分词前处理，无法用普通字符串转义规则还原
                return null;
            }
        }
        return value.toString();
    }
}
