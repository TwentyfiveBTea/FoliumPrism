package io.foliumprism.worker.java;

import org.eclipse.jdt.core.compiler.InvalidInputException;
import org.eclipse.jdt.internal.compiler.CompilationResult;
import org.eclipse.jdt.internal.compiler.Compiler;
import org.eclipse.jdt.internal.compiler.DefaultErrorHandlingPolicies;
import org.eclipse.jdt.internal.compiler.ast.CompilationUnitDeclaration;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.batch.CompilationUnit;
import org.eclipse.jdt.internal.compiler.batch.FileSystem;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileConstants;
import org.eclipse.jdt.internal.compiler.impl.CompilerOptions;
import org.eclipse.jdt.internal.compiler.lookup.MethodBinding;
import org.eclipse.jdt.internal.compiler.parser.Scanner;
import org.eclipse.jdt.internal.compiler.parser.TerminalTokens;
import org.eclipse.jdt.internal.compiler.problem.DefaultProblemFactory;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 每个模块独占 JDT 编译器前端。只向类型环境提供内存语法树和受信运行时的 JRT
 * 不进入编译、生成、注解处理、并行读文件或执行目标代码的阶段
 */
final class JavaModule {

    /**
     * 记录实际完成的解析、绑定及类型环境释放，用于核实不同提取组合的工作量
     */
    interface Observer {

        default void parsed(String file) {}

        default void bound(String file) {}

        default void closed() {}
    }

    private final Compiler compiler;
    private final Runnable check;
    private final Observer observer;
    private final Map<String, CompilationUnitDeclaration> units = new LinkedHashMap<>();

    private JavaModule(FileSystem platform, Runnable check, boolean keepLiterals, Observer observer) {
        this.check = check;
        this.observer = observer;
        CompilerOptions options = new CompilerOptions();
        options.complianceLevel = options.sourceLevel = options.targetJDK = ClassFileConstants.JDK21;
        options.enablePreviewFeatures = false;
        if (keepLiterals) {
            // 保留相邻字符串字面量各自的原文位置，避免解析期折叠为单个区间
            options.parseLiteralExpressionsAsConstants = false;
        }
        options.processAnnotations = false;
        options.generateClassFiles = false;
        // 展示限额不能截掉后续调用核验所需的编译错误
        options.maxProblemsPerUnit = 0;
        compiler = new Compiler(platform, DefaultErrorHandlingPolicies.proceedWithAllProblems(),
                options, result -> {}, new DefaultProblemFactory(Locale.ROOT));
        compiler.useSingleThread = true;
    }

    static Map<String, JavaProjection> read(Map<String, ByteBuffer> files, Runnable check,
                                            List<JavaExtractor> extractors) {
        return read(files, check, extractors, new Observer() {});
    }

    static Map<String, JavaProjection> read(Map<String, ByteBuffer> files, Runnable check,
                                            List<JavaExtractor> extractors, Observer observer) {
        if (files.isEmpty()) {
            return Map.of();
        }
        check.run();
        String jrt = Path.of(System.getProperty("java.home"), "lib", "jrt-fs.jar").toString();
        FileSystem platform = new FileSystem(new String[]{jrt}, new String[0], UTF_8.name());
        try {
            return new JavaModule(platform, check, !extractors.isEmpty(), observer).resolve(files, extractors);
        } finally {
            platform.cleanup();
            observer.closed();
        }
    }

    /**
     * 所有源声明须先进入同一个查找表，避免按文件处理时依赖输入顺序
     */
    private Map<String, JavaProjection> resolve(Map<String, ByteBuffer> files, List<JavaExtractor> extractors) {
        Map<String, JavaProjection> result = new LinkedHashMap<>();
        // 重复类型的恢复结果取决于登记顺序，固定按逻辑文件标识登记
        new TreeMap<>(files).forEach((file, bytes) -> {
            check.run();
            CompilationUnitDeclaration unit = parse(bytes, files.size());
            observer.parsed(file);
            if (unit.compilationResult.hasErrors()) {
                // 语法恢复可能把解析器留在跳过方法体的模式。只重建解析器，保留已登记的同模块类型
                compiler.initializeParser();
                result.put(file, new JavaProjection(List.of(), List.of(), List.of("SYNTAX_ERROR"), true));
                return;
            }
            if (unit.moduleDeclaration != null || !literalStructure(unit.compilationResult.compilationUnit.getContents())) {
                result.put(file, new JavaProjection(List.of(), List.of(), List.of("UNRESOLVED_REFERENCE"), false));
                return;
            }
            units.put(file, unit);
            compiler.lookupEnvironment.buildTypeBindings(unit, null);
        });
        check.run();
        compiler.lookupEnvironment.completeTypeBindings();
        Map<String, JavaDeclarations> declarations = new LinkedHashMap<>();
        Map<JavaDeclarations.Key, Integer> counts = new HashMap<>();
        units.forEach((file, unit) -> {
            check.run();
            compiler.lookupEnvironment.unitBeingCompleted = unit;
            if (unit.scope != null) {
                unit.scope.faultInTypes();
                unit.scope.verifyMethods(compiler.lookupEnvironment.methodVerifier());
            }
            unit.resolve();
            unit.finalizeProblems();
            observer.bound(file);
            declarations.put(file, JavaDeclarations.read(unit, counts));
        });
        Map<MethodBinding, JavaDeclarations.Matches> targets = new IdentityHashMap<>();
        Map<JavaDeclarations.Key, List<JavaProjection.Target>> conflicts = new HashMap<>();
        declarations.forEach((file, source) -> {
            check.run();
            source.markConflicts(counts);
            source.index(file, targets, conflicts);
        });
        declarations.forEach((file, source) -> {
            check.run();
            JavaProjection language = source.project(targets, check);
            if (extractors.isEmpty()) {
                result.put(file, language);
                return;
            }
            JavaSource context = new JavaSource(file, units.get(file), language, check);
            JavaExtractor.Result output = new JavaExtractor.Result();
            for (JavaExtractor extractor : extractors) {
                check.run();
                extractor.extract(context, output);
            }
            result.put(file, output.finish(language));
        });
        return Map.copyOf(result);
    }

    /**
     * 槽位不携带宿主路径。解析后用声明的公开类型填充主类型名，不改动源码或坐标
     */
    private CompilationUnitDeclaration parse(ByteBuffer bytes, int count) {
        CharBuffer input;
        try {
            input = UTF_8.newDecoder().decode(bytes.asReadOnlyBuffer());
        } catch (CharacterCodingException failure) {
            throw new IllegalArgumentException("Java 槽位编码无效", failure);
        }
        char[] contents = new char[input.remaining()];
        input.get(contents);
        // ECJ 的字符输入不消费 UTF-8 BOM，仅在解析副本中占一格，保留原文码元位置
        if (contents.length > 0 && contents[0] == '\uFEFF') {
            contents[0] = ' ';
        }
        CompilationUnit source = new CompilationUnit(contents,
                "Slot" + units.size() + ".java", UTF_8.name());
        CompilationResult result = new CompilationResult(source, units.size(), count, compiler.options.maxProblemsPerUnit);
        CompilationUnitDeclaration unit = compiler.parser.parse(source, result);
        if (unit.types != null) {
            for (TypeDeclaration type : unit.types) {
                if ((type.modifiers & ClassFileConstants.AccPublic) != 0) {
                    source.mainTypeName = type.name;
                    break;
                }
            }
        }
        return unit;
    }

    /**
     * 宿主按原文字面量核对标识符和结构，不能交付经 Unicode 转义还原的语法位置
     * 只对包含转义前缀的文件补做词法检查，允许普通注释、字符串及字符常量中的转义
     */
    private boolean literalStructure(char[] contents) {
        int index = 1;
        while (index < contents.length && !(contents[index - 1] == '\\' && contents[index] == 'u')) {
            index++;
        }
        if (index >= contents.length) {
            return true;
        }
        Scanner scanner = new Scanner(false, false, false, ClassFileConstants.JDK21, null, null, false, false);
        scanner.setSource(contents);
        try {
            for (int token = scanner.getNextToken(); token != TerminalTokens.TokenNameEOF; token = scanner.getNextToken()) {
                check.run();
                if (token != TerminalTokens.TokenNameStringLiteral && token != TerminalTokens.TokenNameTextBlock
                        && token != TerminalTokens.TokenNameCharacterLiteral && scanner.withoutUnicodePtr != 0) {
                    return false;
                }
            }
        } catch (InvalidInputException invalid) {
            return false;
        }
        return true;
    }
}
