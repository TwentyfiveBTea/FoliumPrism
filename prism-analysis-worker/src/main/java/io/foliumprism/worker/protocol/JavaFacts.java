package io.foliumprism.worker.protocol;

import io.foliumprism.worker.java.JavaProjection;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 封口后在同一类型环境解析模块内全部 Java 文件。按声明、调用、框架证据顺序交付
 * 引用只携带模块内逻辑文件标识和声明序号，不传源码片段或 JDT 对象
 */
final class JavaFacts {

    private JavaFacts() {}

    static Extractor.Prepared prepare(String kind, Map<String, ByteBuffer> files, Set<String> capabilities,
                                      Runnable check) throws IOException {
        return prepared(files, capabilities, check, JavaProjection.read(files, check, capabilities));
    }

    static Extractor.Prepared prepareOriginalMvc(String kind, Map<String, ByteBuffer> files, Set<String> capabilities,
                                                 Runnable check) throws IOException {
        return prepared(files, capabilities, check, JavaProjection.readMvc(files, check));
    }

    private static Extractor.Prepared prepared(Map<String, ByteBuffer> files, Set<String> capabilities,
                                               Runnable check, Map<String, JavaProjection> projections) throws IOException {
        if (!projections.keySet().equals(files.keySet())) {
            throw new IOException();
        }
        return (file, output) -> emit(projections.get(file), capabilities, check, output);
    }

    private static void emit(JavaProjection projection, Set<String> capabilities, Runnable check,
                             Extractor.Output output) throws IOException {
        if (projection.failed()) {
            output.send("PROBLEM", "JAVA", "JAVA_REJECTED", Map.of("reason", "SYNTAX_ERROR"));
            return;
        }
        for (JavaProjection.Declaration declaration : projection.declarations()) {
            check.run();
            Map<String, Object> data = new TreeMap<>(Map.of(
                    "kind", declaration.kind(), "owner", declaration.owner(), "name", declaration.name(),
                    "signature", declaration.signature(), "binding", declaration.binding(),
                    "start", declaration.start(), "end", declaration.end()));
            data.put("evidence", List.of(declaration.evidenceStart(), declaration.evidenceEnd()));
            output.send("FACT", "JAVA", "JAVA_DECLARATION", data);
        }
        for (JavaProjection.Call call : projection.calls()) {
            check.run();
            Map<String, Object> data = new TreeMap<>(Map.of(
                    "caller", call.caller(), "ordinal", call.ordinal(), "receiver", call.receiver(),
                    "name", call.name(), "arguments", call.arguments(), "start", call.start(), "end", call.end()));
            data.put("reason", call.reason());
            data.put("anchor", call.anchor().stream().map(step -> List.of(step.role(), step.index())).toList());
            data.put("targets", call.targets().stream().map(target -> List.of(target.file(), target.declaration())).toList());
            output.send("FACT", "JAVA", "JAVA_CALL", data);
        }
        Map<String, Integer> counts = new TreeMap<>();
        for (String capability : capabilities) {
            if (!capability.equals("JAVA")) {
                counts.put(capability, 0);
            }
        }
        for (JavaProjection.MvcAnnotation item : projection.annotations()) {
            check.run();
            annotation(item, check, output);
            counts.compute(item.capability(), (key, count) -> count + 1);
        }
        output.send("FACT", "JAVA", "JAVA_END", Map.of("declarations", projection.declarations().size(),
                "calls", projection.calls().size(), "diagnostics", projection.diagnostics(), "counts", counts));
    }

    /**
     * 注解帧只携带白名单名称和同文件原文区间，属性及叶子顺序保持不变
     */
    private static void annotation(JavaProjection.MvcAnnotation item, Runnable check, Extractor.Output output)
            throws IOException {
        List<List<?>> attributes = new ArrayList<>();
        for (JavaProjection.Attribute attribute : item.attributes()) {
            check.run();
            attributes.add(List.of(attribute.key(), attribute.start(), attribute.end(), attribute.form(),
                    attribute.leaves().stream().map(range -> List.of(range.start(), range.end())).toList()));
        }
        JavaProjection.Range source = item.source();
        output.send("FACT", item.capability(), "MVC_ANNOTATION", Map.of(
                "declaration", item.declaration(), "annotation", item.annotation(),
                "start", item.start(), "end", item.end(),
                "source", source == null ? List.of() : List.of(source.start(), source.end()),
                "attributes", attributes));
    }
}
