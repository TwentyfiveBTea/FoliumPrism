package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import io.foliumprism.worker.java.JavaProjection.Range;
import org.eclipse.jdt.core.compiler.CharOperation;
import org.eclipse.jdt.internal.compiler.ast.Annotation;
import org.eclipse.jdt.internal.compiler.ast.ArrayInitializer;
import org.eclipse.jdt.internal.compiler.ast.Expression;
import org.eclipse.jdt.internal.compiler.ast.ImportReference;
import org.eclipse.jdt.internal.compiler.ast.MemberValuePair;
import org.eclipse.jdt.internal.compiler.ast.NameReference;
import org.eclipse.jdt.internal.compiler.ast.QualifiedNameReference;
import org.eclipse.jdt.internal.compiler.lookup.Binding;
import org.eclipse.jdt.internal.compiler.lookup.SourceTypeBinding;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 共享直接注解的来源核验、映射成员与原文坐标提取。模块不加载 Spring 制品，
 * 因此可绑定的同名类型来自其他声明，不能替代约定的导入或全限定名
 */
final class SpringMappings {

    private static final String WEB = "org.springframework.web.bind.annotation.";
    static final Map<String, String> TYPES = Map.of(
            "RequestMapping", WEB + "RequestMapping",
            "GetMapping", WEB + "GetMapping", "PostMapping", WEB + "PostMapping",
            "PutMapping", WEB + "PutMapping", "DeleteMapping", WEB + "DeleteMapping",
            "PatchMapping", WEB + "PatchMapping");
    private static final Set<String> MAPPING_KEYS = Set.of(
            "value", "path", "method", "params", "headers", "consumes", "produces");
    private static final Set<String> METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    private final JavaSource source;
    private final JavaExtractor.Result result;
    private final String capability;
    private final MvcLiterals literals;

    SpringMappings(JavaSource source, JavaExtractor.Result result, String capability) {
        this.source = source;
        this.result = result;
        this.capability = capability;
        this.literals = new MvcLiterals(source.unit, source.check);
    }

    static String name(Annotation annotation) {
        return new String(annotation.type.getLastToken());
    }

    private ImportReference origin(Annotation annotation) {
        return annotation.type.getTypeName().length == 1 ? source.explicitImport(name(annotation)) : null;
    }

    boolean matches(Annotation annotation, String expected) {
        ImportReference origin = origin(annotation);
        return matches(annotation.type.getTypeName(), expected, origin, false)
                && !shadowed(annotation, origin, expected);
    }

    boolean uncertainPrefix(Annotation annotation) {
        return annotation.type.getTypeName().length == 1 && (source.ambiguous("RequestMapping")
                || origin(annotation) == null && !Binding.isValid(annotation.type.resolvedType));
    }

    /**
     * 先核对所属声明及直接来源，再读取映射属性。类级只接受 RequestMapping
     */
    void mapping(int offset, Annotation annotation, boolean eligible, boolean method) {
        String name = name(annotation);
        String expected = TYPES.get(name);
        if (expected == null) {
            return;
        }
        if (!eligible || (!method && !name.equals("RequestMapping")) || !matches(annotation, expected)) {
            // 无法排除类级映射时保留缺口，避免把方法路径当作完整路径
            if (eligible && !method && name.equals("RequestMapping") && uncertainPrefix(annotation)) {
                result.add(new MvcAnnotation(source.index(offset), "UNRESOLVED_MAPPING", annotation.sourceStart,
                        annotation.declarationSourceEnd + 1, null, List.of(), capability));
            }
            result.unresolved();
            return;
        }
        record(offset, annotation, attributes(annotation, MAPPING_KEYS, true));
    }

    void record(int offset, Annotation annotation, List<Attribute> values) {
        ImportReference origin = origin(annotation);
        Range range = origin == null ? null : new Range(origin.declarationSourceStart, origin.declarationEnd + 1);
        result.add(new MvcAnnotation(source.index(offset), name(annotation), annotation.sourceStart,
                annotation.declarationSourceEnd + 1, range, values, capability));
    }

    /**
     * 缺少 Spring 制品时，编译器会退回同包其他文件中的顶层类型。显式单类型导入优先于它，
     * 但不能覆盖当前文件、成员类型，或模块内伪造的框架全名
     */
    private boolean shadowed(Annotation annotation, ImportReference origin, String expected) {
        if (!Binding.isValid(annotation.type.resolvedType)) {
            return false;
        }
        return origin == null || !(annotation.type.resolvedType instanceof SourceTypeBinding type)
                || type.isNestedType() || type.scope == null
                || type.scope.referenceContext.compilationResult == source.unit.compilationResult
                || expected.equals(new String(CharOperation.concatWith(type.compoundName, '.')));
    }

    /**
     * 先按成员统计重复键，再拆分数组，避免把无效的重复声明当作合法的多个取值
     * 不同别名保留各自的来源，由宿主比对实际值。客户端单值成员的数组整体保留为未知
     */
    List<Attribute> attributes(Annotation annotation, Set<String> keys, boolean arrays) {
        MemberValuePair[] pairs = annotation.memberValuePairs();
        Map<String, Integer> counts = new HashMap<>();
        for (MemberValuePair pair : pairs) {
            String key = new String(pair.name);
            if (keys.contains(key)) {
                counts.merge(key, 1, Integer::sum);
            }
        }
        List<Attribute> result = new ArrayList<>();
        for (MemberValuePair pair : pairs) {
            String key = new String(pair.name);
            if (!keys.contains(key)) {
                continue;
            }
            boolean duplicate = counts.get(key) > 1;
            if (arrays && pair.value instanceof ArrayInitializer array) {
                if (array.expressions == null || array.expressions.length == 0) {
                    result.add(new Attribute(key, array.sourceStart, array.sourceEnd + 1,
                            duplicate ? "UNKNOWN" : "EMPTY", List.of()));
                } else {
                    for (Expression expression : array.expressions) {
                        result.add(attribute(key, expression, duplicate));
                    }
                }
            } else {
                result.add(attribute(key, pair.value, duplicate));
            }
        }
        return result;
    }

    private Attribute attribute(String key, Expression expression, boolean duplicate) {
        source.check.run();
        int start = expression.sourceStart;
        int end = expression.sourceEnd + 1;
        if (duplicate) {
            return new Attribute(key, start, end, "UNKNOWN", List.of());
        }
        if (key.equals("method")) {
            Range method = requestMethod(expression);
            return method == null ? new Attribute(key, start, end, "UNKNOWN", List.of())
                    : new Attribute(key, start, end, "METHOD", List.of(method));
        }
        List<Range> leaves = literals.read(expression);
        return new Attribute(key, start, end, leaves.isEmpty() ? "UNKNOWN" : "STRING", leaves);
    }

    /**
     * 仅接受直接枚举项，依次核对全名、枚举类型的显式导入或枚举项的静态导入
     */
    private Range requestMethod(Expression expression) {
        if (!(expression instanceof NameReference reference) || Binding.isValid(reference.binding)) {
            return null;
        }
        char[][] tokens = reference.getName();
        String method = new String(tokens[tokens.length - 1]);
        String owner = WEB + "RequestMethod";
        if (!METHODS.contains(method)) {
            return null;
        }
        if (tokens.length == 2) {
            String type = new String(tokens[0]);
            if (!matches(new char[][]{tokens[0]}, owner, source.explicitImport(type), false)) {
                return null;
            }
        } else if (!matches(tokens, owner + "." + method, source.explicitImport(method), true)) {
            return null;
        }
        if (reference instanceof QualifiedNameReference qualified) {
            long position = qualified.sourcePositions[tokens.length - 1];
            return new Range((int) (position >>> 32), (int) position + 1);
        }
        return expression.sourceEnd + 1 - expression.sourceStart == method.length()
                ? new Range(expression.sourceStart, expression.sourceEnd + 1) : null;
    }

    private boolean matches(char[][] tokens, String expected, ImportReference origin, boolean isStatic) {
        if (tokens.length == 1) {
            if (origin == null || origin.isStatic() != isStatic || source.ambiguous(new String(tokens[0]))) {
                return false;
            }
            tokens = origin.tokens;
        }
        return expected.equals(new String(CharOperation.concatWith(tokens, '.')));
    }
}
