package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Declaration;
import io.foliumprism.worker.java.JavaProjection.Target;
import org.eclipse.jdt.core.compiler.CharOperation;
import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.internal.compiler.ast.AbstractMethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.Argument;
import org.eclipse.jdt.internal.compiler.ast.CompilationUnitDeclaration;
import org.eclipse.jdt.internal.compiler.ast.FieldDeclaration;
import org.eclipse.jdt.internal.compiler.ast.MethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.lookup.Binding;
import org.eclipse.jdt.internal.compiler.lookup.ExtraCompilerModifiers;
import org.eclipse.jdt.internal.compiler.lookup.MethodBinding;
import org.eclipse.jdt.internal.compiler.lookup.TagBits;
import org.eclipse.jdt.internal.compiler.lookup.TypeBinding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 将编译器按成员种类分组的声明还原为源码顺序，只保留可回查的显式声明
 */
final class JavaDeclarations {

    private final List<Declaration> declarations = new ArrayList<>();
    private final Set<String> diagnostics = new TreeSet<>();
    private final NavigableMap<Integer, Integer> errors = new TreeMap<>();
    private final Map<Integer, AbstractMethodDeclaration> methods = new HashMap<>();

    record Matches(boolean conflict, List<Target> targets) {}

    record Key(String kind, String owner, String name, List<String> signature) {

        Key(Declaration item) {
            this(item.kind(), item.owner(), item.name(), item.signature());
        }
    }

    static JavaDeclarations read(CompilationUnitDeclaration unit, Map<Key, Integer> counts) {
        JavaDeclarations result = new JavaDeclarations();
        if (unit.types != null) {
            String owner = unit.currentPackage == null ? "<default>"
                    : new String(CharOperation.concatWith(unit.currentPackage.tokens, '.'));
            for (TypeDeclaration type : unit.types) {
                result.type(type, owner);
            }
        }
        result.declarations.sort(Comparator.comparingInt(Declaration::start));
        for (Declaration item : result.declarations) {
            counts.merge(new Key(item), 1, Integer::sum);
        }
        if (unit.compilationResult.hasErrors()) {
            for (IProblem problem : unit.compilationResult.getErrors()) {
                result.diagnostics.add(diagnostic(problem.getID()));
                result.errors.put(problem.getSourceStart(), problem.getID());
            }
        }
        return result;
    }

    private static String diagnostic(int id) {
        return switch (id) {
            case IProblem.UndefinedType, IProblem.ArgumentTypeNotFound, IProblem.ImportNotFound,
                    IProblem.FieldTypeNotFound, IProblem.ReturnTypeNotFound, IProblem.ExceptionTypeNotFound,
                    IProblem.InterfaceNotFound, IProblem.SuperclassNotFound, IProblem.MissingTypeInMethod,
                    IProblem.MissingTypeInConstructor -> "MISSING_DEPENDENCY";
            case IProblem.SuperInterfacesCollide, IProblem.BoundHasConflictingArguments,
                    IProblem.DuplicateMethod, IProblem.DuplicateField, IProblem.DuplicateTypes,
                    IProblem.DuplicateNestedType, IProblem.ConflictingImport, IProblem.DuplicateImport, IProblem.ImportAmbiguous,
                    IProblem.ArgumentTypeAmbiguous, IProblem.AmbiguousType, IProblem.FieldTypeAmbiguous,
                    IProblem.AmbiguousMethod, IProblem.AmbiguousConstructor -> "BINDING_CONFLICT";
            default -> "UNRESOLVED_REFERENCE";
        };
    }

    /**
     * 仅在可比较的声明键重复时判定冲突，缺失类型的占位符不代表相同类型
     * 按源码顺序把冲突传递至该类型的成员及方法参数，其他重载不受影响
     */
    void markConflicts(Map<Key, Integer> counts) {
        // 类型重名时，双方即使各自只有一个同名方法也不能成为唯一目标
        Set<String> conflicts = new HashSet<>();
        boolean importConflict = errors.containsValue(IProblem.DuplicateImport)
                || errors.containsValue(IProblem.ConflictingImport) || errors.containsValue(IProblem.ImportAmbiguous);
        declarations.replaceAll(item -> {
            boolean duplicate = counts.get(new Key(item)) > 1 && !item.signature().contains("?")
                    && !item.owner().contains("?");
            if (!duplicate && !conflicts.contains(item.owner()) && (!importConflict || item.kind().equals("TYPE"))) {
                return item;
            }
            if (item.kind().equals("TYPE")) {
                conflicts.add(typePath(item.owner(), item.name()));
            } else if (item.kind().equals("METHOD") || item.kind().equals("CONSTRUCTOR")) {
                conflicts.add(scope(item.owner(), item.name(), item.signature()));
            }
            diagnostics.add("BINDING_CONFLICT");
            return new Declaration(item.kind(), item.owner(), item.name(), item.signature(), "CONFLICT",
                    item.start(), item.end(), item.evidenceStart(), item.evidenceEnd());
        });
    }

    /**
     * 以原始方法对象定位已核实目标。JDT 可能只为同签名重复声明的首项保留绑定，
     * 让该绑定共享同一冲突列表，全部文件登记完成后再查候选
     */
    void index(String file, Map<MethodBinding, Matches> targets, Map<Key, List<Target>> conflicts) {
        for (int i = 0; i < declarations.size(); i++) {
            Declaration item = declarations.get(i);
            AbstractMethodDeclaration method = methods.get(item.start());
            if (method == null) {
                continue;
            }
            Target target = new Target(file, i);
            if (item.binding().equals("VERIFIED")) {
                targets.put(method.binding.original(), new Matches(false, List.of(target)));
            } else if (item.binding().equals("CONFLICT")) {
                List<Target> group = conflicts.computeIfAbsent(new Key(item), key -> new ArrayList<>());
                group.add(target);
                if (Binding.isValid(method.binding)) {
                    targets.put(method.binding.original(), new Matches(true, group));
                }
            }
        }
    }

    JavaProjection project(Map<MethodBinding, Matches> targets, Runnable check,
                           CompilationUnitDeclaration unit, JavaModule.Annotations mode) {
        JavaCalls calls = new JavaCalls(targets, errors, diagnostics, check);
        for (int i = 0; i < declarations.size(); i++) {
            AbstractMethodDeclaration method = methods.get(declarations.get(i).start());
            if (method != null) {
                calls.collect(i, method, declarations.get(i).binding().equals("CONFLICT"));
            }
        }
        List<JavaProjection.MvcAnnotation> annotations = mode == JavaModule.Annotations.NONE ? List.of()
                : MvcAnnotations.read(unit, declarations, diagnostics, check, mode == JavaModule.Annotations.FEIGN);
        return new JavaProjection(declarations, calls.result(), List.copyOf(diagnostics), false, annotations);
    }

    private void type(TypeDeclaration type, String owner) {
        String name = new String(type.name);
        declarations.add(new Declaration("TYPE", owner, name, List.of(), quality(type.binding),
                type.sourceStart, type.sourceEnd + 1));
        String path = typePath(owner, name);
        if (type.fields != null) {
            for (FieldDeclaration field : type.fields) {
                if (field.name != null) {
                    declarations.add(new Declaration("FIELD", path, new String(field.name), List.of(),
                            field.binding == null || erasure(field.binding.type).equals("?") ? "INCOMPLETE" : "VERIFIED",
                            field.sourceStart, field.sourceEnd + 1));
                }
            }
        }
        if (type.methods != null) {
            for (AbstractMethodDeclaration method : type.methods) {
                if (!method.isDefaultConstructor() && !method.isClinit() && method.sourceStart > type.sourceEnd) {
                    method(method, path);
                }
            }
        }
        if (type.memberTypes != null) {
            for (TypeDeclaration nested : type.memberTypes) {
                type(nested, path);
            }
        }
    }

    /**
     * 方法身份使用声明的擦除签名，证据额外保留返回类型和参数表。紧凑构造器的形参由
     * 记录组件推导，只用于签名，不在原组件位置伪造第二份参数声明
     */
    private void method(AbstractMethodDeclaration method, String owner) {
        String name = new String(method.selector);
        List<String> signature = method.arguments == null ? List.of() : Arrays.stream(method.arguments)
                .map(argument -> erasure(argument.type.resolvedType)).toList();
        int start = method.sourceStart;
        methods.put(start, method);
        int end = start + method.selector.length;
        int evidenceStart = start;
        int evidenceEnd = end;
        String binding = signature.contains("?") ? "INCOMPLETE" : quality(method.binding);
        if (method instanceof MethodDeclaration declaration) {
            evidenceStart = declaration.returnType.sourceStart;
            evidenceEnd = ((method.modifiers & ExtraCompilerModifiers.AccSemicolonBody) != 0
                    ? method.declarationSourceEnd : method.sourceEnd) + 1;
            if (erasure(declaration.returnType.resolvedType).equals("?")) {
                binding = "INCOMPLETE";
            }
        }
        declarations.add(new Declaration(method.isConstructor() ? "CONSTRUCTOR" : "METHOD", owner, name, signature,
                binding, start, end, evidenceStart, evidenceEnd));
        if (method.arguments != null && method.arguments.length > 0 && method.arguments[0].sourceStart > start) {
            String scope = scope(owner, name, signature);
            for (int i = 0; i < method.arguments.length; i++) {
                Argument argument = method.arguments[i];
                declarations.add(new Declaration("PARAMETER", scope, new String(argument.name), List.of(),
                        scope.contains("?") ? "INCOMPLETE" : "VERIFIED",
                        argument.sourceStart, argument.sourceEnd + 1));
            }
        }
    }

    private static String typePath(String owner, String name) {
        return owner.equals("<default>") ? name : owner + "." + name;
    }

    private static String scope(String owner, String name, List<String> signature) {
        return owner + "." + name + "(" + String.join(",", signature) + ")";
    }

    private static String quality(Binding binding) {
        return Binding.isValid(binding) ? "VERIFIED" : "INCOMPLETE";
    }

    static String erasure(TypeBinding binding) {
        if (!Binding.isValid(binding) || (binding.tagBits & TagBits.HasMissingType) != 0) {
            return "?";
        }
        TypeBinding leaf = binding.leafComponentType().erasure();
        if (!Binding.isValid(leaf) || leaf.isLocalType() || (leaf.tagBits & TagBits.HasMissingType) != 0) {
            return "?";
        }
        String prefix = leaf.isBaseType() ? "" : new String(leaf.qualifiedPackageName());
        return (prefix.isEmpty() ? "" : prefix + ".") + new String(leaf.qualifiedSourceName())
                + "[]".repeat(binding.dimensions());
    }
}
