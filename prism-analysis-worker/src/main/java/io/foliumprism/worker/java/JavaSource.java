package io.foliumprism.worker.java;

import org.eclipse.jdt.internal.compiler.ast.ASTNode;
import org.eclipse.jdt.internal.compiler.ast.AbstractMethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.CompilationUnitDeclaration;
import org.eclipse.jdt.internal.compiler.ast.ImportReference;
import org.eclipse.jdt.internal.compiler.ast.MethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 模块内单个已绑定文件的只读视图。按原始声明序号建立索引，供同批提取器复用，
 * 同名显式导入保留歧义，星号导入不用于确认直接来源
 */
final class JavaSource {

    final String file;
    final CompilationUnitDeclaration unit;
    final JavaProjection language;
    final Runnable check;
    private final Map<String, ImportReference> imports = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Map<Integer, Integer> indices = new HashMap<>();

    JavaSource(String file, CompilationUnitDeclaration unit, JavaProjection language, Runnable check) {
        this.file = file;
        this.unit = unit;
        this.language = language;
        this.check = check;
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
        for (int i = 0; i < language.declarations().size(); i++) {
            indices.put(language.declarations().get(i).start(), i);
        }
    }

    ImportReference explicitImport(String name) {
        return imports.get(name);
    }

    boolean ambiguous(String name) {
        return ambiguous.contains(name);
    }

    int index(int offset) {
        return indices.get(offset);
    }

    void forEachType(Consumer<TypeDeclaration> action) {
        visit(unit.types, action);
    }

    private void visit(TypeDeclaration[] types, Consumer<TypeDeclaration> action) {
        if (types != null) {
            for (TypeDeclaration type : types) {
                check.run();
                action.accept(type);
                visit(type.memberTypes, action);
            }
        }
    }

    void forEachMethod(TypeDeclaration type, Consumer<MethodDeclaration> action) {
        if (type.methods != null) {
            for (AbstractMethodDeclaration method : type.methods) {
                if (method instanceof MethodDeclaration declaration && indices.containsKey(method.sourceStart)) {
                    check.run();
                    action.accept(declaration);
                }
            }
        }
    }
}
