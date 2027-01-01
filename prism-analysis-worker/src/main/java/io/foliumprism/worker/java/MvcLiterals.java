package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Range;
import org.eclipse.jdt.internal.compiler.ast.ASTNode;
import org.eclipse.jdt.internal.compiler.ast.BinaryExpression;
import org.eclipse.jdt.internal.compiler.ast.CompilationUnitDeclaration;
import org.eclipse.jdt.internal.compiler.ast.Expression;
import org.eclipse.jdt.internal.compiler.ast.FieldDeclaration;
import org.eclipse.jdt.internal.compiler.ast.NameReference;
import org.eclipse.jdt.internal.compiler.ast.OperatorIds;
import org.eclipse.jdt.internal.compiler.ast.StringLiteral;
import org.eclipse.jdt.internal.compiler.ast.StringLiteralConcatenation;
import org.eclipse.jdt.internal.compiler.impl.Constant;
import org.eclipse.jdt.internal.compiler.lookup.Binding;
import org.eclipse.jdt.internal.compiler.lookup.FieldBinding;
import org.eclipse.jdt.internal.compiler.lookup.SourceTypeBinding;
import org.eclipse.jdt.internal.compiler.lookup.TypeIds;

import java.util.ArrayList;
import java.util.List;

/**
 * 将字符串属性追溯至同一文件内的直接双引号字面量，保持拼接顺序
 * 引用链及重复展开受限，任一片段不可核验时放弃整个属性值
 */
final class MvcLiterals {

    private static final int MAX_DEPTH = 64;
    private static final int MAX_LEAVES = 256;

    private final CompilationUnitDeclaration unit;
    private final Runnable check;

    MvcLiterals(CompilationUnitDeclaration unit, Runnable check) {
        this.unit = unit;
        this.check = check;
    }

    List<Range> read(Expression expression) {
        List<Range> leaves = new ArrayList<>();
        return collect(expression, leaves, 0) ? leaves : List.of();
    }

    /**
     * 仅沿字符串加法和已绑定的本文件常量递归，保持原始字面量顺序，超出上限则整项未知
     */
    private boolean collect(Expression expression, List<Range> leaves, int depth) {
        check.run();
        if (depth >= MAX_DEPTH || leaves.size() >= MAX_LEAVES) {
            return false;
        }
        if (expression.getClass() == StringLiteral.class) {
            char[] text = unit.compilationResult.compilationUnit.getContents();
            if (text[expression.sourceStart] != '"' || text[expression.sourceEnd] != '"') {
                return false;
            }
            leaves.add(new Range(expression.sourceStart, expression.sourceEnd + 1));
            return true;
        }
        if (expression instanceof StringLiteralConcatenation concat) {
            for (StringLiteral literal : concat.getLiterals()) {
                if (!collect(literal, leaves, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (expression instanceof BinaryExpression binary
                && ((binary.bits & ASTNode.OperatorMASK) >>> ASTNode.OperatorSHIFT) == OperatorIds.PLUS) {
            return collect(binary.left, leaves, depth + 1) && collect(binary.right, leaves, depth + 1);
        }
        if (expression instanceof NameReference name) {
            FieldBinding field = name.lastFieldBinding();
            if (Binding.isValid(field) && field.isStatic() && field.isFinal()
                    && field.type.id == TypeIds.T_JavaLangString && field.constant() != Constant.NotAConstant
                    && field.declaringClass instanceof SourceTypeBinding owner && owner.scope != null
                    && owner.scope.referenceContext.compilationResult == unit.compilationResult) {
                FieldDeclaration source = field.sourceField();
                return source != null && source.initialization != null && collect(source.initialization, leaves, depth + 1);
            }
        }
        return false;
    }
}
