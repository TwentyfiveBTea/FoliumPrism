package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaDeclarations.Matches;
import io.foliumprism.worker.java.JavaProjection.Call;
import io.foliumprism.worker.java.JavaProjection.Step;
import io.foliumprism.worker.java.JavaProjection.Target;
import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.internal.compiler.ASTVisitor;
import org.eclipse.jdt.internal.compiler.ast.AbstractMethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.AllocationExpression;
import org.eclipse.jdt.internal.compiler.ast.ConstructorDeclaration;
import org.eclipse.jdt.internal.compiler.ast.Expression;
import org.eclipse.jdt.internal.compiler.ast.Invocation;
import org.eclipse.jdt.internal.compiler.ast.LambdaExpression;
import org.eclipse.jdt.internal.compiler.ast.MessageSend;
import org.eclipse.jdt.internal.compiler.ast.QualifiedAllocationExpression;
import org.eclipse.jdt.internal.compiler.ast.ReferenceExpression;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.lookup.Binding;
import org.eclipse.jdt.internal.compiler.lookup.BlockScope;
import org.eclipse.jdt.internal.compiler.lookup.MethodBinding;
import org.eclipse.jdt.internal.compiler.lookup.Scope;
import org.eclipse.jdt.internal.compiler.lookup.TagBits;
import org.eclipse.jdt.internal.compiler.lookup.TypeBinding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;

import static io.foliumprism.worker.java.JavaDeclarations.erasure;

/**
 * 以方法体的顶层语句构造锚点。同一语句中的链式及嵌套调用按语法树先序编号
 * 仅将同一类型环境中找到的原始声明映射到目标槽位
 */
final class JavaCalls extends ASTVisitor {

    private final Map<MethodBinding, Matches> targets;
    private final Set<String> diagnostics;
    private final NavigableMap<Integer, Integer> errors;
    private final Runnable check;
    private final List<Call> calls = new ArrayList<>();
    private final List<Expression[]> argumentsByCall = new ArrayList<>();
    private int caller;
    private boolean callerConflict;
    private int statement;
    private int ordinal;
    private int lambdaDepth;

    JavaCalls(Map<MethodBinding, Matches> targets, NavigableMap<Integer, Integer> errors,
              Set<String> diagnostics, Runnable check) {
        this.errors = errors;
        this.targets = targets;
        this.diagnostics = diagnostics;
        this.check = check;
    }

    void collect(int index, AbstractMethodDeclaration method, boolean conflict) {
        if (method instanceof ConstructorDeclaration constructor && constructor.constructorCall != null
                && !constructor.constructorCall.isImplicitSuper()) {
            diagnostics.add("UNRESOLVED_REFERENCE");
        }
        if (method.statements == null) {
            return;
        }
        caller = index;
        callerConflict = conflict;
        for (statement = 0; statement < method.statements.length; statement++) {
            check.run();
            ordinal = 0;
            method.statements[statement].traverse(this, method.scope);
        }
    }

    /**
     * 语法树先序的逆序保证内层先核验。即使 JDT 未报告错误，未解子调用也会使对应实参失效
     * 平台声明可提供静态类型，方法引用及回调体不当作本次执行的未解调用
     */
    List<Call> result() {
        NavigableSet<Integer> unresolved = new TreeSet<>();
        for (int i = calls.size() - 1; i >= 0; i--) {
            check.run();
            Call call = calls.get(i);
            Expression[] arguments = argumentsByCall.get(i);
            Integer nested = unresolved.ceiling(call.start());
            if (nested != null && nested < call.end() && arguments != null) {
                List<String> types = new ArrayList<>(call.arguments());
                String reason = "UNRESOLVED_REFERENCE";
                for (int j = 0; j < arguments.length; j++) {
                    Integer first = unresolved.ceiling(arguments[j].sourceStart);
                    if (first != null && first <= arguments[j].sourceEnd) {
                        types.set(j, "?");
                        reason = "UNKNOWN_ARGUMENT";
                    }
                }
                call = new Call(call.caller(), call.anchor(), call.ordinal(), call.receiver(), call.name(),
                        types, reason, call.targets(), call.start(), call.end());
                calls.set(i, call);
            }
            switch (call.reason()) {
                case "", "EXTERNAL_DECLARATION", "METHOD_REFERENCE", "LAMBDA_BODY" -> {}
                default -> unresolved.add(call.start());
            }
        }
        return calls;
    }

    @Override
    public boolean visit(LambdaExpression node, BlockScope scope) {
        lambdaDepth++;
        return true;
    }

    @Override
    public void endVisit(LambdaExpression node, BlockScope scope) {
        lambdaDepth--;
    }

    @Override
    public boolean visit(MessageSend node, BlockScope scope) {
        add(node, new String(node.selector), node.actualReceiverType, scope);
        return true;
    }

    @Override
    public boolean visit(AllocationExpression node, BlockScope scope) {
        add(node, new String(node.type.getLastToken()), node.resolvedType, scope);
        return true;
    }

    @Override
    public boolean visit(QualifiedAllocationExpression node, BlockScope scope) {
        if (node.anonymousType != null) {
            diagnostics.add("UNRESOLVED_REFERENCE");
            return false;
        }
        return visit((AllocationExpression) node, scope);
    }

    @Override
    public boolean visit(ReferenceExpression node, BlockScope scope) {
        String name = node.isConstructorReference() ? "new" : new String(node.selector);
        record(node, name, erasure(node.receiverType), List.of(), "METHOD_REFERENCE",
                node.isConstructorReference() ? List.of() : candidates(node.binding));
        return true;
    }

    @Override
    public boolean visit(TypeDeclaration node, BlockScope scope) {
        // 局部类的方法属于独立词法作用域，不能挂在外层调用者上
        diagnostics.add("UNRESOLVED_REFERENCE");
        return false;
    }

    /**
     * JDT 在歧义、实参错误或接收者未解时仍可能返回匹配度最高的声明
     * 逐项排除嵌套错误，并用代入后的方法形参复核装箱、拓宽及可变参数
     */
    private <T extends Expression & Invocation> void add(T node, String name, TypeBinding receiver, BlockScope scope) {
        check.run();
        Expression[] arguments = node.arguments() == null ? new Expression[0] : node.arguments();
        TypeBinding[] actual = new TypeBinding[arguments.length];
        List<String> types = new ArrayList<>(arguments.length);
        for (int i = 0; i < arguments.length; i++) {
            Expression argument = arguments[i];
            actual[i] = argument.resolvedType;
            types.add(hasError(argument) || actual[i] == TypeBinding.NULL || actual[i] == TypeBinding.VOID
                    ? "?" : erasure(actual[i]));
        }
        MethodBinding method = node.binding();
        String owner = erasure(receiver);
        Integer problem = errors.get(node.nameSourceStart());
        Matches matches = Binding.isValid(method) ? targets.get(method.original()) : null;
        if (callerConflict) {
            record(node, name, owner, types, "BINDING_CONFLICT", List.of());
        } else if (problem != null && (problem == IProblem.AmbiguousMethod || problem == IProblem.AmbiguousConstructor)) {
            List<Target> alternatives = alternatives(node, receiver, actual, scope);
            record(node, name, owner, types, alternatives.size() > 1 ? "AMBIGUOUS" : "BINDING_CONFLICT", alternatives);
        } else if (matches != null && matches.conflict()) {
            record(node, name, owner, types, "BINDING_CONFLICT", matches.targets());
        } else if (types.contains("?")) {
            record(node, name, owner, types, "UNKNOWN_ARGUMENT", candidates(method));
        } else if (owner.equals("?") || hasError(node) || !Binding.isValid(method)
                || scope.parameterCompatibilityLevel(method, actual) == Scope.NOT_COMPATIBLE) {
            record(node, name, owner, types, "UNRESOLVED_REFERENCE", List.of());
        } else if ((receiver.tagBits & TagBits.HierarchyHasProblems) != 0) {
            record(node, name, owner, types, "BINDING_CONFLICT", candidates(method));
        } else if (receiver.isRawType() || method.declaringClass.isRawType()) {
            record(node, name, owner, types, "UNRESOLVED_REFERENCE", candidates(method));
        } else {
            List<Target> matched = candidates(method);
            String reason = !matched.isEmpty() ? "" : method.declaringClass.isBinaryBinding()
                    ? "EXTERNAL_DECLARATION" : "UNRESOLVED_REFERENCE";
            record(node, name, owner, types, reason, matched);
        }
    }

    private boolean hasError(Expression expression) {
        Integer first = errors.ceilingKey(expression.sourceStart);
        return first != null && first <= expression.sourceEnd;
    }

    private List<Target> candidates(MethodBinding method) {
        Matches matches = Binding.isValid(method) ? targets.get(method.original()) : null;
        return matches == null ? List.of() : matches.targets();
    }

    /**
     * 仅当编译器报告歧义时枚举接收者的同名方法，复验可见性和实参兼容性
     * 候选按文件槽位及声明序号排序，避免依赖编译器内部遍历顺序
     */
    private List<Target> alternatives(Invocation site, TypeBinding receiver, TypeBinding[] actual, BlockScope scope) {
        if (!Binding.isValid(receiver) || site.binding() == null || Arrays.stream(actual).anyMatch(t -> !Binding.isValid(t))) {
            return List.of();
        }
        List<Target> result = new ArrayList<>();
        for (MethodBinding method : receiver.getMethods(site.binding().selector)) {
            if (method.canBeSeenBy(receiver, site, scope)
                    && scope.parameterCompatibilityLevel(method, actual) != Scope.NOT_COMPATIBLE) {
                result.addAll(candidates(method));
            }
        }
        return result.stream().distinct().sorted(Comparator.comparing(Target::file)
                .thenComparingInt(Target::declaration)).toList();
    }

    private void record(Expression node, String name, String owner, List<String> types, String reason,
                        List<Target> matched) {
        // 注册回调不能证明回调体已被调用，保留原始方法候选和其他未解原因
        if (lambdaDepth > 0 && reason.isEmpty()) {
            reason = "LAMBDA_BODY";
        }
        argumentsByCall.add(node instanceof Invocation invocation
                ? invocation.arguments() == null ? new Expression[0] : invocation.arguments() : null);
        calls.add(new Call(caller, List.of(new Step("statement", statement)), ordinal++, owner,
                name, types, reason, matched, node.sourceStart, node.sourceEnd + 1));
    }
}
