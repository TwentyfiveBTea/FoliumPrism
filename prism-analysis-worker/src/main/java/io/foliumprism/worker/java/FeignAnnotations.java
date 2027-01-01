package io.foliumprism.worker.java;

import org.eclipse.jdt.internal.compiler.ast.Annotation;
import org.eclipse.jdt.internal.compiler.ast.MethodDeclaration;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileConstants;
import org.eclipse.jdt.internal.compiler.lookup.ExtraCompilerModifiers;

import java.util.Set;

/**
 * 仅从直接标注的 OpenFeign 接口收集请求，排除普通接口、默认方法和本地实现
 */
final class FeignAnnotations implements JavaExtractor {

    private static final String FEIGN_CLIENT = "FeignClient";
    private static final String OPEN_FEIGN = "org.springframework.cloud.openfeign.FeignClient";
    private static final Set<String> CLIENT_KEYS = Set.of("name", "value", "contextId", "url", "path");

    @Override
    public void extract(JavaSource source, Result result) {
        SpringMappings mappings = new SpringMappings(source, result, "OPEN_FEIGN");
        source.forEachType(type -> {
            boolean contract = TypeDeclaration.kind(type.modifiers) == TypeDeclaration.INTERFACE_DECL;
            boolean client = type.annotations != null && collectClient(type, contract, mappings, result);
            if (contract) {
                source.forEachMethod(type, method -> {
                    if (method.annotations != null) {
                        boolean eligible = client && remoteMethod(method);
                        for (Annotation annotation : method.annotations) {
                            mappings.mapping(method.sourceStart, annotation, eligible, true);
                        }
                    }
                });
            }
        });
    }

    /**
     * 只有唯一直接标注的接口才可提供客户端方法。类型级 RequestMapping 与客户端契约冲突，
     * 保留接口证据和诊断，不将不完整的路径当成请求
     */
    private boolean collectClient(TypeDeclaration type, boolean contract, SpringMappings mappings, Result result) {
        Annotation client = null;
        boolean invalidPrefix = false;
        for (Annotation annotation : type.annotations) {
            String name = SpringMappings.name(annotation);
            if (!FEIGN_CLIENT.equals(name)) {
                if (contract && SpringMappings.TYPES.containsKey(name)) {
                    result.unresolved();
                    if (name.equals("RequestMapping")) {
                        invalidPrefix |= mappings.matches(annotation, SpringMappings.TYPES.get(name))
                                || mappings.uncertainPrefix(annotation);
                    }
                }
                continue;
            }
            if (!contract || !mappings.matches(annotation, OPEN_FEIGN)) {
                result.unresolved();
                continue;
            }
            if (client != null) {
                result.unresolved();
                return false;
            }
            client = annotation;
        }
        if (client == null) {
            return false;
        }
        mappings.record(type.sourceStart, client, mappings.attributes(client, CLIENT_KEYS, false));
        return !invalidPrefix;
    }

    private static boolean remoteMethod(MethodDeclaration method) {
        return (method.modifiers & ExtraCompilerModifiers.AccSemicolonBody) != 0
                && (method.modifiers & ClassFileConstants.AccPrivate) == 0
                && !method.isStatic() && !method.isDefaultMethod();
    }
}
