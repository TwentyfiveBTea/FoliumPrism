package io.foliumprism.workspace.input;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 宿主按文件复核后的语言事实，保留声明、调用、固定分类、注解的受限投影及原文坐标
 * 声明按源码顺序排列，跨文件引用在同一模块全部到齐后解析
 */
public record JavaFacts(List<Declaration> declarations, List<Call> calls, List<String> diagnostics, boolean failed,
                        List<Annotation> annotations) {

    private static final Set<String> DIAGNOSTICS = Set.of("SYNTAX_ERROR", "MISSING_DEPENDENCY",
            "BINDING_CONFLICT", "UNRESOLVED_REFERENCE");

    public JavaFacts(List<Declaration> declarations, List<Call> calls, List<String> diagnostics, boolean failed) {
        this(declarations, calls, diagnostics, failed, List.of());
    }

    public JavaFacts {
        annotations = List.copyOf(annotations);
        declarations = List.copyOf(declarations);
        calls = List.copyOf(calls);
        diagnostics = List.copyOf(diagnostics);
        int count = declarations.size();
        if (annotations.stream().anyMatch(item -> item.declaration() < 0 || item.declaration() >= count)
                || !DIAGNOSTICS.containsAll(diagnostics) || Set.copyOf(diagnostics).size() != diagnostics.size()
                || failed && (!annotations.isEmpty() || !declarations.isEmpty()
                || !calls.isEmpty() || !diagnostics.contains("SYNTAX_ERROR"))) {
            throw new IllegalArgumentException("Java 文件状态与事实不一致");
        }
    }

    /**
     * 已按原文复核的直接注解。声明序号从零开始，全限定写法没有独立的导入证据
     */
    public record Annotation(int declaration, String name, Location location, Location imported,
                             List<Attribute> attributes, int ordinal) {

        public Annotation {
            if (ordinal < 0) {
                throw new IllegalArgumentException("注解序号无效");
            }
            Objects.requireNonNull(name);
            Objects.requireNonNull(location);
            attributes = List.copyOf(attributes);
        }
    }

    /**
     * 数组按元素保留位置，未知值为 null。常量来源与属性使用处分别留证
     */
    public record Attribute(String key, String value, Location location, List<Location> sources,
                            boolean restricted) {

        public Attribute(String key, String value, Location location, List<Location> sources) {
            this(key, value, location, sources, false);
        }

        public Attribute {
            if (restricted && value != null) {
                throw new IllegalArgumentException("受限注解属性不得携带原值");
            }
            Objects.requireNonNull(key);
            Objects.requireNonNull(location);
            sources = List.copyOf(sources);
        }

        @Override
        @JsonValue
        public String toString() {
            return "注解属性已省略";
        }
    }

    /**
     * 方法定位到方法头，其他声明定位到名称，参数按声明顺序保留擦除类型
     */
    public record Declaration(SymbolKind kind, String owner, String name, List<String> signature, Binding binding,
                              Location location) {

        public Declaration {
            signature = List.copyOf(signature);
            Objects.requireNonNull(location);
        }

        public boolean provisional() {
            return binding == Binding.CONFLICT || binding == Binding.INCOMPLETE;
        }

        /**
         * 协议核验与最终入图使用同一身份构造规则，只有临时符号的身份依赖文件内结构序号
         */
        public Symbol symbol(String module, String file, int index) {
            return new Symbol(module, file, kind, owner, name, signature, binding,
                    provisional() ? List.of(index) : List.of());
        }

        @Override
        @JsonValue
        public String toString() {
            return "Java 声明已省略";
        }
    }

    /**
     * caller 为本文件从零开始的声明序号，位置覆盖整个调用，空原因仅用于已核验的唯一目标
     */
    public record Call(int caller, List<Step> anchor, int ordinal, String receiver, String name,
                       List<String> arguments, String reason, List<Target> targets, Location location) {

        public Call {
            anchor = List.copyOf(anchor);
            arguments = List.copyOf(arguments);
            targets = List.copyOf(targets);
            Objects.requireNonNull(location);
            if (reason.isEmpty() && targets.size() != 1) {
                throw new IllegalArgumentException("已核验的 Java 调用必须有唯一目标");
            }
        }

        @Override
        @JsonValue
        public String toString() {
            return "Java 调用已省略";
        }
    }

    public record Step(String role, int index) {}

    /**
     * 文件使用本次清单的逻辑标识，声明序号在目标文件内从零计数
     */
    public record Target(String file, int declaration) {}

    @Override
    @JsonValue
    public String toString() {
        return "JavaFacts[declarations=" + declarations.size() + ", calls=" + calls.size() + ", failed=" + failed + "]";
    }
}
