package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.Declaration;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import io.foliumprism.worker.java.JavaProjection.Range;
import org.eclipse.jdt.core.compiler.CharOperation;
import org.eclipse.jdt.internal.compiler.ast.ASTNode;
import org.eclipse.jdt.internal.compiler.ast.AbstractMethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.Annotation;
import org.eclipse.jdt.internal.compiler.ast.ArrayInitializer;
import org.eclipse.jdt.internal.compiler.ast.CompilationUnitDeclaration;
import org.eclipse.jdt.internal.compiler.ast.Expression;
import org.eclipse.jdt.internal.compiler.ast.ImportReference;
import org.eclipse.jdt.internal.compiler.ast.MemberValuePair;
import org.eclipse.jdt.internal.compiler.ast.MethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.NameReference;
import org.eclipse.jdt.internal.compiler.ast.QualifiedNameReference;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileConstants;
import org.eclipse.jdt.internal.compiler.lookup.Binding;
import org.eclipse.jdt.internal.compiler.lookup.SourceTypeBinding;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从同一棵 JDT 语法树定位直接 MVC 注解。模块不加载 Spring 制品，
 * 因此可绑定的同名类型来自其他声明，不能替代约定的导入或全限定名
 */
final class MvcAnnotations {

    private static final String WEB = "org.springframework.web.bind.annotation.";
    private static final Map<String, String> TYPES = Map.of(
            "Controller", "org.springframework.stereotype.Controller", "RestController", WEB + "RestController",
            "RequestMapping", WEB + "RequestMapping",
            "GetMapping", WEB + "GetMapping", "PostMapping", WEB + "PostMapping");
    private static final Set<String> KEYS = Set.of(
            "value", "path", "method", "params", "headers", "consumes", "produces");
    private static final Set<String> METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    private final Map<String, ImportReference> imports = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Map<Integer, Integer> indices = new HashMap<>();
    private final List<MvcAnnotation> result = new ArrayList<>();
    private final Set<String> diagnostics;
    private final Runnable check;
    private final CompilationUnitDeclaration unit;
    private final MvcLiterals literals;

    private MvcAnnotations(CompilationUnitDeclaration unit, List<Declaration> declarations,
                           Set<String> diagnostics, Runnable check) {
        this.unit = unit;
        this.diagnostics = diagnostics;
        this.check = check;
        this.literals = new MvcLiterals(unit, check);
        if (unit.imports != null) {
            for (ImportReference item : unit.imports) {
                if ((item.bits & ASTNode.OnDemand) == 0) {
                    String name = new String(item.tokens[item.tokens.length - 1]);
                    if (imports.putIfAbsent(name, item) != null) {
                        ambiguous.add(name);
                    }
                }
            }
        }
        for (int i = 0; i < declarations.size(); i++) {
            indices.put(declarations.get(i).start(), i);
        }
    }

    static List<MvcAnnotation> read(CompilationUnitDeclaration unit, List<Declaration> declarations,
                                    Set<String> diagnostics, Runnable check) {
        if (unit.types == null) {
            return List.of();
        }
        MvcAnnotations reader = new MvcAnnotations(unit, declarations, diagnostics, check);
        for (TypeDeclaration type : unit.types) {
            reader.type(type);
        }
        reader.result.sort(Comparator.comparingInt(MvcAnnotation::start));
        return reader.result;
    }

    private void type(TypeDeclaration type) {
        check.run();
        int kind = TypeDeclaration.kind(type.modifiers);
        boolean concrete = (kind == TypeDeclaration.CLASS_DECL || kind == TypeDeclaration.RECORD_DECL)
                && (type.modifiers & ClassFileConstants.AccAbstract) == 0;
        if (type.annotations != null) {
            for (Annotation annotation : type.annotations) {
                collect(type.sourceStart, annotation, concrete, false);
            }
        }
        if (type.methods != null) {
            for (AbstractMethodDeclaration method : type.methods) {
                if (method instanceof MethodDeclaration && method.annotations != null
                        && indices.containsKey(method.sourceStart)) {
                    for (Annotation annotation : method.annotations) {
                        collect(method.sourceStart, annotation, concrete, true);
                    }
                }
            }
        }
        if (type.memberTypes != null) {
            for (TypeDeclaration member : type.memberTypes) {
                type(member);
            }
        }
    }

    private void collect(int offset, Annotation annotation, boolean concrete, boolean method) {
        char[][] tokens = annotation.type.getTypeName();
        String name = new String(tokens[tokens.length - 1]);
        String expected = TYPES.get(name);
        if (expected == null) {
            return;
        }
        ImportReference origin = tokens.length == 1 ? imports.get(name) : null;
        boolean controller = name.equals("Controller") || name.equals("RestController");
        if (!concrete || (!name.equals("RequestMapping") && controller == method)
                || !matches(tokens, expected, origin, false) || shadowed(annotation, origin, expected)) {
            // 无法排除类级映射时保留缺口，避免把方法路径当作完整路径
            if (concrete && !method && name.equals("RequestMapping") && tokens.length == 1
                    && (ambiguous.contains(name) || origin == null && !Binding.isValid(annotation.type.resolvedType))) {
                result.add(new MvcAnnotation(indices.get(offset), "UNRESOLVED_MAPPING", annotation.sourceStart,
                        annotation.declarationSourceEnd + 1, null, List.of()));
            }
            diagnostics.add("UNRESOLVED_REFERENCE");
            return;
        }
        Range source = origin == null ? null : new Range(origin.declarationSourceStart, origin.declarationEnd + 1);
        result.add(new MvcAnnotation(indices.get(offset), name, annotation.sourceStart,
                annotation.declarationSourceEnd + 1, source, controller ? List.of() : attributes(annotation)));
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
                || type.scope.referenceContext.compilationResult == unit.compilationResult
                || expected.equals(new String(CharOperation.concatWith(type.compoundName, '.')));
    }

    /**
     * 先按成员统计重复键，再拆分数组，避免把无效的重复声明当作合法的多个取值
     * 不同别名保留各自的来源，由宿主比对实际值
     */
    private List<Attribute> attributes(Annotation annotation) {
        MemberValuePair[] pairs = annotation.memberValuePairs();
        Map<String, Integer> counts = new HashMap<>();
        for (MemberValuePair pair : pairs) {
            String key = new String(pair.name);
            if (KEYS.contains(key)) {
                counts.merge(key, 1, Integer::sum);
            }
        }
        List<Attribute> result = new ArrayList<>();
        for (MemberValuePair pair : pairs) {
            String key = new String(pair.name);
            if (!KEYS.contains(key)) {
                continue;
            }
            boolean duplicate = counts.get(key) > 1;
            if (pair.value instanceof ArrayInitializer array) {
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
        check.run();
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
            if (!matches(new char[][]{tokens[0]}, owner, imports.get(type), false)) {
                return null;
            }
        } else if (!matches(tokens, owner + "." + method, imports.get(method), true)) {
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
            if (origin == null || origin.isStatic() != isStatic || ambiguous.contains(new String(tokens[0]))) {
                return false;
            }
            tokens = origin.tokens;
        }
        return expected.equals(new String(CharOperation.concatWith(tokens, '.')));
    }
}
