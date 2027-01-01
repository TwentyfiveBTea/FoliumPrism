package io.foliumprism.worker.java;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * 单份 Java 源文件的语言事实，位置按原文 UTF-16 码元计数，区间左闭右开
 */
public record JavaProjection(List<Declaration> declarations, List<Call> calls,
                             List<String> diagnostics, boolean failed, List<MvcAnnotation> annotations) {

    public JavaProjection(List<Declaration> declarations, List<Call> calls,
                          List<String> diagnostics, boolean failed) {
        this(declarations, calls, diagnostics, failed, List.of());
    }

    public JavaProjection {
        declarations = List.copyOf(declarations);
        calls = List.copyOf(calls);
        diagnostics = List.copyOf(diagnostics);
        annotations = List.copyOf(annotations);
    }

    /**
     * 同一模块的槽位在独立类型环境中解析，只读内存输入，取消信号原样传播
     */
    public static Map<String, JavaProjection> read(Map<String, ByteBuffer> files, Runnable check) {
        return JavaModule.read(files, check, JavaModule.Annotations.NONE);
    }

    /**
     * 在同一次模块解析中增加 MVC 直接注解证据，名称仅根据源码判定
     */
    public static Map<String, JavaProjection> readMvc(Map<String, ByteBuffer> files, Runnable check) {
        return JavaModule.read(files, check, JavaModule.Annotations.MVC);
    }

    /**
     * 在同一次模块解析中保留 MVC 证据并提取 OpenFeign 接口的直接注解坐标
     */
    public static Map<String, JavaProjection> readFeign(Map<String, ByteBuffer> files, Runnable check) {
        return JavaModule.read(files, check, JavaModule.Annotations.FEIGN);
    }

    /**
     * 同一槽位内的原文位置，右端不含
     */
    public record Range(int start, int end) {}

    /**
     * 注解对应的零基声明序号、注解整体位置与显式导入，使用全限定名时导入为空
     */
    public record MvcAnnotation(int declaration, String annotation, int start, int end, Range source,
                                List<Attribute> attributes) {

        public MvcAnnotation {
            attributes = List.copyOf(attributes);
        }
    }

    /**
     * 一项属性值或数组元素的原文位置，叶子按求值顺序指向字面量或枚举项
     */
    public record Attribute(String key, int start, int end, String form, List<Range> leaves) {

        public Attribute {
            leaves = List.copyOf(leaves);
        }
    }

    /**
     * 位置覆盖声明名，方法证据另含返回类型及参数，签名按参数顺序记录擦除类型
     */
    public record Declaration(String kind, String owner, String name, List<String> signature, String binding,
                              int start, int end, int evidenceStart, int evidenceEnd) {

        public Declaration(String kind, String owner, String name, List<String> signature, String binding,
                           int start, int end) {
            this(kind, owner, name, signature, binding, start, end, start, end);
        }

        public Declaration {
            signature = List.copyOf(signature);
        }
    }

    /**
     * 调用区间覆盖整个表达式，只有唯一核验的直接调用使用空原因
     */
    public record Call(int caller, List<Step> anchor, int ordinal, String receiver, String name,
                       List<String> arguments, String reason, List<Target> targets, int start, int end) {

        public Call {
            anchor = List.copyOf(anchor);
            arguments = List.copyOf(arguments);
            targets = List.copyOf(targets);
        }
    }

    public record Step(String role, int index) {}

    /**
     * 同一批次内的目标文件槽位和从零开始的声明序号
     */
    public record Target(String file, int declaration) {}
}
