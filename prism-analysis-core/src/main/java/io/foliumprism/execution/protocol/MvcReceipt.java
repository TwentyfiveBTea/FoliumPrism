package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Declaration;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.execution.protocol.JavaReceipt.list;
import static io.foliumprism.execution.protocol.JavaReceipt.number;
import static io.foliumprism.execution.protocol.JavaReceipt.require;
import static io.foliumprism.execution.protocol.JavaReceipt.text;

/**
 * 按词法边界核验注解、唯一显式导入与声明的相对位置。符号绑定仍由语言进程完成
 */
final class MvcReceipt {

    // 两级路径拼合后仍应低于规范 JSON 的单字符串字节上限
    static final int MAX_LEAVES = 256;
    private static final long ATTRIBUTE_BYTES = 256;
    private static final long LEAF_BYTES = 128;
    private static final long DECODE_BYTES_PER_UNIT = 2L * Character.BYTES;
    private static final int MAX_SOURCE_UNITS = 16 * 1024;
    static final String WEB = "org.springframework.web.bind.annotation.";
    private static final Set<String> MAPPINGS = Set.of("GetMapping", "PostMapping", "PutMapping",
            "DeleteMapping", "PatchMapping", "RequestMapping");

    private final JavaPositions positions;
    private final EvidenceSource evidence;
    private final String source;
    private final Map<String, Origin> imports = new HashMap<>();
    private MvcArguments reader;
    private final Map<Integer, Integer> ordinals = new HashMap<>();
    private int scanned = -1;
    private int previousEnd;
    private int target;

    MvcReceipt(JavaPositions positions, EvidenceSource evidence) throws IOException {
        this.positions = positions;
        this.evidence = evidence;
        source = positions.text();
        for (int i = positions.next(source.startsWith("\uFEFF") ? 1 : 0); i < source.length();) {
            int end = positions.tokenEnd(i);
            if (source.charAt(i) == '{') {
                break;
            }
            if (source.startsWith("import", i) && end == i + 6) {
                end = readImport(i, end);
            }
            i = positions.next(end);
        }
    }

    private int readImport(int start, int index) throws IOException {
        int next = positions.next(index);
        boolean member = source.startsWith("static", next) && positions.tokenEnd(next) == next + 6;
        int first = member ? positions.next(next + 6) : next;
        int end = qualifiedEnd(first);
        int semicolon = positions.next(end);
        require(source.startsWith(";", semicolon));
        String name = compact(first, end);
        String key = name.substring(name.lastIndexOf('.') + 1);
        imports.merge(key, new Origin(name, member, start, semicolon + 1), (a, b) -> Origin.AMBIGUOUS);
        return semicolon + 1;
    }

    private int qualifiedEnd(int first) throws IOException {
        int end = positions.tokenEnd(first);
        while (source.startsWith(".", positions.next(end))) {
            end = positions.tokenEnd(positions.next(positions.next(end) + 1));
        }
        return end;
    }

    String compact(int start, int end) throws IOException {
        StringBuilder result = new StringBuilder();
        for (int i = start; i < end;) {
            int limit = positions.tokenEnd(i);
            require(limit <= end);
            result.append(source, i, limit);
            i = positions.next(limit);
        }
        return result.toString();
    }

    Location imported(String key, String expected, boolean member) throws IOException {
        Origin origin = imports.get(key);
        require(origin != null && origin.name.equals(expected) && origin.member == member);
        return evidence.location(origin.start, origin.end);
    }

    /**
     * 先核实声明和注解全名，再对照原文复核参数。未确认的类映射只保留位置，不能读取取值
     */
    Annotation read(Map<?, ?> frame, int start, int end, List<Declaration> declarations, List<Integer> names)
            throws IOException {
        require(frame.size() == 9 && start >= previousEnd && start < end && end <= source.length()
                && source.startsWith("@", start) && positions.next(start) == start);
        int index = number(frame.get("declaration"));
        while (target < names.size() && names.get(target) < start) {
            target++;
        }
        require(index == target && index < names.size() && end <= names.get(index));
        String name = text(frame.get("annotation"));
        boolean controller = name.equals("RestController") || name.equals("Controller");
        SymbolKind kind = declarations.get(index).kind();
        boolean client = name.equals("FeignClient");
        boolean gap = name.equals("UNRESOLVED_MAPPING");
        require(kind == SymbolKind.TYPE ? controller || client || gap || name.equals("RequestMapping")
                : kind == SymbolKind.METHOD && MAPPINGS.contains(name));
        int first = positions.next(start + 1);
        int last = qualifiedEnd(first);
        String written = compact(first, last);
        if (client) {
            positions.requireInterface(names.get(index));
        }
        String expected = switch (name) {
            case "Controller" -> "org.springframework.stereotype.Controller";
            case "FeignClient" -> "org.springframework.cloud.openfeign.FeignClient";
            default -> WEB + name;
        };
        List<?> span = list(frame.get("source"));
        Location origin = null;
        if (gap) {
            require(written.equals("RequestMapping") && span.isEmpty()
                    && (!imports.containsKey(written) || imports.get(written) == Origin.AMBIGUOUS));
        } else if (written.equals(name)) {
            origin = imported(name, expected, false);
            Origin entry = imports.get(name);
            require(entry.end <= start && span.equals(List.of(entry.start, entry.end)));
        } else {
            require(written.equals(expected) && span.isEmpty());
        }
        int next = positions.next(last);
        boolean arguments = source.startsWith("(", next);
        require(end == (arguments ? positions.close(next) + 1 : last));
        int ordinal = ordinal(start, names);
        previousEnd = end;
        List<?> attributes = list(frame.get("attributes"));
        if (controller || gap || !arguments) {
            require(attributes.isEmpty());
            return new Annotation(index, name, evidence.location(start, end), origin, List.of(), ordinal);
        }
        if (reader == null) {
            reader = new MvcArguments(this, positions, evidence, declarations);
        }
        return new Annotation(index, name, evidence.location(start, end), origin,
                reader.read(next, end - 1, attributes, client), ordinal);
    }

    /**
     * 帧中没有原文，重复引用同一常量也要按展开成本预留内存
     */
    static long retainedBytes(Map<?, ?> frame) throws IOException {
        long bytes = 0;
        for (Object entry : list(frame.get("attributes"))) {
            List<?> item = list(entry);
            require(item.size() == 5);
            List<?> leaves = list(item.getLast());
            require(leaves.size() <= MAX_LEAVES);
            bytes += ATTRIBUTE_BYTES;
            long units = 0;
            for (Object leaf : leaves) {
                List<?> span = JavaReceipt.pair(leaf);
                int length = number(span.getLast()) - number(span.getFirst());
                require(length > 0);
                units += length;
                if (units > MAX_SOURCE_UNITS) {
                    throw new WorkerException(TaskCode.RESOURCE_LIMIT);
                }
                bytes += LEAF_BYTES + DECODE_BYTES_PER_UNIT * length;
            }
        }
        return bytes;
    }

    /**
     * 每个声明只扫描一次前导区，按所有直接注解而非仅 MVC 注解计算序号。
     * 跳过括号中的嵌套注解，在成员边界清空前一声明的标记
     */
    private int ordinal(int start, List<Integer> names) throws IOException {
        if (scanned != target) {
            ordinals.clear();
            int name = names.get(target);
            int begin = target == 0 ? 0 : names.get(target - 1);
            for (int i = positions.next(begin); i < name;) {
                char token = source.charAt(i);
                if (token == '@') {
                    ordinals.put(i, ordinals.size());
                } else if (";{}=".indexOf(token) >= 0) {
                    ordinals.clear();
                }
                if (token == '(' && positions.close(i) < name) {
                    i = positions.next(positions.close(i) + 1);
                } else {
                    i = positions.next(positions.tokenEnd(i));
                }
            }
            scanned = target;
        }
        require(ordinals.containsKey(start));
        return ordinals.get(start);
    }

    private record Origin(String name, boolean member, int start, int end) {

        private static final Origin AMBIGUOUS = new Origin("", false, 0, 0);
    }
}
