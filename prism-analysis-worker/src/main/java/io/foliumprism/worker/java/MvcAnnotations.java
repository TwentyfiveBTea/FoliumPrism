package io.foliumprism.worker.java;

import org.eclipse.jdt.internal.compiler.ast.Annotation;
import org.eclipse.jdt.internal.compiler.ast.TypeDeclaration;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileConstants;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 仅具体类和记录类型提供 MVC 映射。旧 MVC_V1 沿用原有快捷注解范围和接口诊断，
 * 新能力将接口的映射交由接口提取器判断，不为客户端方法附加 MVC 诊断
 */
record MvcAnnotations(boolean legacy) implements JavaExtractor {

    private static final Map<String, String> CONTROLLERS = Map.of(
            "Controller", "org.springframework.stereotype.Controller",
            "RestController", "org.springframework.web.bind.annotation.RestController");
    private static final Set<String> EXTENDED = Set.of("PutMapping", "DeleteMapping", "PatchMapping");

    @Override
    public void extract(JavaSource source, Result result) {
        SpringMappings mappings = new SpringMappings(source, result, "SPRING_MVC");
        source.forEachType(type -> {
            int kind = TypeDeclaration.kind(type.modifiers);
            boolean concrete = (kind == TypeDeclaration.CLASS_DECL || kind == TypeDeclaration.RECORD_DECL)
                    && (type.modifiers & ClassFileConstants.AccAbstract) == 0;
            boolean inspectMappings = legacy || kind != TypeDeclaration.INTERFACE_DECL;
            collect(mappings, result, type.sourceStart, type.annotations, concrete, inspectMappings, false);
            source.forEachMethod(type, method -> collect(mappings, result, method.sourceStart,
                    method.annotations, concrete, inspectMappings, true));
        });
    }

    private void collect(SpringMappings mappings, Result result, int offset, Annotation[] annotations,
                         boolean concrete, boolean inspectMappings, boolean method) {
        if (annotations == null) {
            return;
        }
        for (Annotation annotation : annotations) {
            String name = SpringMappings.name(annotation);
            String controller = CONTROLLERS.get(name);
            if (controller != null) {
                if (concrete && !method && mappings.matches(annotation, controller)) {
                    mappings.record(offset, annotation, List.of());
                } else {
                    result.unresolved();
                }
            } else if (inspectMappings && !(legacy && EXTENDED.contains(name))) {
                mappings.mapping(offset, annotation, concrete, method);
            }
        }
    }
}
