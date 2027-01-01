package io.foliumprism.worker.java;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        return read(files, check, Set.of("JAVA"));
    }

    /**
     * 按已协商的能力共享一次模块解析。必须包含 JAVA，可独立选择 MVC 与 OpenFeign，
     * 同批次的 CONFIG 由配置入口处理。未知能力或遗漏语言依赖时拒绝整个请求
     */
    public static Map<String, JavaProjection> read(Map<String, ByteBuffer> files, Runnable check,
                                                   Set<String> capabilities) {
        return JavaModule.read(files, check, JavaExtractor.select(capabilities));
    }

    /**
     * 兼容 MVC_V1，仅交付原有直接注解集合，快捷映射限于 GET 与 POST
     */
    public static Map<String, JavaProjection> readMvc(Map<String, ByteBuffer> files, Runnable check) {
        return JavaModule.read(files, check, List.of(new MvcAnnotations(true)));
    }

    /**
     * 在同一次模块解析中保留 MVC 证据并提取 OpenFeign 接口的直接注解坐标
     */
    public static Map<String, JavaProjection> readFeign(Map<String, ByteBuffer> files, Runnable check) {
        return read(files, check, Set.of("JAVA", "SPRING_MVC", "OPEN_FEIGN"));
    }

    /**
     * 同一槽位内的原文位置，右端不含
     */
    public record Range(int start, int end) {}

    /**
     * 注解对应的零基声明序号、注解整体位置与显式导入，使用全限定名时导入为空
     * 能力归属由声明的提取器给出，同名方法映射可分别属于 SPRING_MVC 或 OPEN_FEIGN
     */
    public record MvcAnnotation(int declaration, String annotation, int start, int end, Range source,
                                List<Attribute> attributes, String capability) {

        /**
         * 兼容旧构造方式。无所属声明信息时，只有 FeignClient 本身可直接判定为客户端注解
         */
        public MvcAnnotation(int declaration, String annotation, int start, int end, Range source,
                             List<Attribute> attributes) {
            this(declaration, annotation, start, end, source, attributes,
                    annotation.equals("FeignClient") ? "OPEN_FEIGN" : "SPRING_MVC");
        }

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
