package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 仅由 Worker 在模块内注册的同步提取器。只读访问已经完成绑定的语法树和语言事实，
 * 禁止保留上下文或向公共投影交付编译器对象
 */
@FunctionalInterface
interface JavaExtractor {

    static List<JavaExtractor> select(Set<String> capabilities) {
        return select(capabilities, Map.of("SPRING_MVC", new MvcAnnotations(false),
                "OPEN_FEIGN", new FeignAnnotations()));
    }

    /**
     * 仅调度登记在进程内的扩展。按名称排序使执行顺序与集合迭代顺序无关
     */
    static List<JavaExtractor> select(Set<String> capabilities, Map<String, JavaExtractor> registered) {
        if (!capabilities.contains("JAVA")) {
            throw new IllegalArgumentException("缺少 Java 语言能力");
        }
        List<JavaExtractor> result = new ArrayList<>();
        for (String capability : new TreeSet<>(capabilities)) {
            if (capability.equals("JAVA") || capability.equals("CONFIG")) {
                continue;
            }
            JavaExtractor extractor = registered.get(capability);
            if (extractor == null) {
                throw new IllegalArgumentException("未知 Java 提取能力");
            }
            result.add(extractor);
        }
        return result;
    }

    /**
     * 在当前文件的语言事实冻结后追加投影，异常交由模块统一清理并向上传播
     */
    void extract(JavaSource source, Result result);

    /**
     * 同一文件的扩展事实按原文位置合并，诊断按名称去重，不改变语言层声明序号
     */
    final class Result {

        private final List<MvcAnnotation> annotations = new ArrayList<>();
        private final Set<String> diagnostics = new TreeSet<>();

        void add(MvcAnnotation annotation) {
            annotations.add(annotation);
        }

        void unresolved() {
            diagnostics.add("UNRESOLVED_REFERENCE");
        }

        JavaProjection finish(JavaProjection language) {
            if (annotations.isEmpty() && diagnostics.isEmpty()) {
                return language;
            }
            diagnostics.addAll(language.diagnostics());
            annotations.sort(Comparator.comparingInt(MvcAnnotation::start));
            return new JavaProjection(language.declarations(), language.calls(), List.copyOf(diagnostics),
                    language.failed(), annotations);
        }
    }
}
