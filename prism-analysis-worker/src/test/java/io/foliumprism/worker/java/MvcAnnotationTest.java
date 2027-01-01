package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import io.foliumprism.worker.java.JavaProjection.Range;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static org.junit.jupiter.api.Assertions.*;

class MvcAnnotationTest {

    @Test
    void onlyExplicitImportsAndFullyQualifiedNamesIdentifyDirectAnnotations() {
        String imported = "import org.springframework.web.bind.annotation.RestController;";
        String text = "\uFEFF// 🧭\r\n" + imported + " // 控制器\r\n"
                + "@RestController // 订单\r\nclass Orders {}\r\n"
                + "@org.springframework.stereotype.Controller class Users {}";
        List<MvcAnnotation> result = project(text).annotations();
        assertEquals(List.of("RestController", "Controller"), result.stream().map(MvcAnnotation::annotation).toList());
        assertEquals(List.of(0, 1), result.stream().map(MvcAnnotation::declaration).toList());
        Range origin = result.getFirst().source();
        assertEquals(imported, text.substring(origin.start(), origin.end()));
        assertNull(result.getLast().source());
        assertEquals(List.of("@RestController", "@org.springframework.stereotype.Controller"),
                result.stream().map(item -> text.substring(item.start(), item.end())).toList());
        for (String prefix : List.of("", "import other.RestController;",
                "import org.springframework.web.bind.annotation.*;",
                imported + "import other.RestController;",
                imported + "@interface RestController {}",
                imported + "class Outer { @interface RestController {} @RestController class Inner {} }")) {
            String sample = prefix.contains("Inner") ? prefix : prefix + "@RestController class Users {}";
            JavaProjection skipped = project(sample);
            assertFalse(skipped.failed());
            assertTrue(skipped.annotations().isEmpty(), sample);
            assertTrue(skipped.diagnostics().contains("UNRESOLVED_REFERENCE"), sample);
        }
    }

    @Test
    void unverifiedClassMappingIsNotAnEmptyPrefix() {
        String text = """
                import org.springframework.web.bind.annotation.*;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.bind.annotation.GetMapping;
                @RestController @RequestMapping("/api") class Products {
                    @GetMapping("/x") void read() {}
                }
                """;
        JavaProjection facts = project(text);
        assertTrue(facts.diagnostics().contains("UNRESOLVED_REFERENCE"));
        assertEquals(List.of("RestController", "UNRESOLVED_MAPPING", "GetMapping"),
                facts.annotations().stream().map(MvcAnnotation::annotation).toList());
    }

    @Test
    void explicitImportWinsOverSiblingFileButAnUnimportedSiblingIsNotSpring() {
        String header = "package sample;";
        String explicit = "import org.springframework.web.bind.annotation.GetMapping;";
        String first = "class Products { @GetMapping(\"/products\") void read() {} }";
        String second = "class About { @GetMapping(\"/about\") void about() {} }";
        String local = "@interface GetMapping { String value(); }";
        Map<String, JavaProjection> results = JavaProjection.readMvc(Map.of(
                "first", source(header + explicit + first), "second", source(header + second),
                "local", source(header + local)), () -> {});
        assertTrue(results.get("second").annotations().isEmpty());
        assertEquals(1, results.get("first").annotations().size());
    }

    @Test
    void moduleDeclarationsCannotImpersonateFrameworkAnnotations() {
        String text = """
                import org.springframework.web.bind.annotation.GetMapping;
                class Orders {
                    @GetMapping("/items") void read() {}
                    @org.springframework.web.bind.annotation.GetMapping void list() {}
                }
                """;
        String substitute = "package org.springframework.web.bind.annotation; "
                + "public @interface GetMapping { String value() default \"\"; }";
        JavaProjection result = JavaProjection.readMvc(Map.of("orders", source(text),
                "same", source(substitute)), () -> {}).get("orders");
        assertTrue(result.annotations().isEmpty());
        assertTrue(result.diagnostics().contains("UNRESOLVED_REFERENCE"));
    }

    @Test
    void controllerNamesAreNeverPrefixesAndOnlyConcreteTypesOfferMappings() {
        String text = """
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.bind.annotation.RequestMapping;
                @Controller("aboutBean") // 关于
                class About {}
                @RestController(value = "otherBean")
                @RequestMapping(name = "display", path = {"/products", "/goods"})
                class Products { @Controller @RequestMapping("/orders") class Orders {} }
                @Controller interface Api {}
                @RestController abstract class Base {}
                @Controller @interface Custom {}
                """;
        JavaProjection projection = project(text);
        List<MvcAnnotation> result = projection.annotations();
        assertEquals(List.of("Controller", "RestController", "RequestMapping", "Controller", "RequestMapping"),
                result.stream().map(MvcAnnotation::annotation).toList());
        assertEquals(List.of("About", "Products", "Products", "Orders", "Orders"),
                result.stream().map(item -> projection.declarations().get(item.declaration()).name()).toList());
        assertTrue(projection.diagnostics().contains("UNRESOLVED_REFERENCE"));
        assertEquals(List.of("@Controller(\"aboutBean\")", "@RestController(value = \"otherBean\")", "@Controller"),
                result.stream().filter(item -> item.annotation().endsWith("Controller"))
                        .map(item -> text.substring(item.start(), item.end())).toList());
        assertTrue(result.stream().filter(item -> item.annotation().endsWith("Controller"))
                .allMatch(item -> item.attributes().isEmpty()));
        List<Attribute> paths = result.stream().flatMap(item -> item.attributes().stream()).toList();
        assertEquals(List.of("path", "path", "value"), paths.stream().map(Attribute::key).toList());
        assertEquals(List.of("\"/products\"", "\"/goods\"", "\"/orders\""),
                paths.stream().map(item -> text.substring(item.start(), item.end())).toList());
        for (Attribute path : paths) {
            assertEquals("STRING", path.form());
            assertEquals(List.of(new Range(path.start(), path.end())), path.leaves());
        }
    }

    static JavaProjection project(String text) {
        return JavaProjection.readMvc(Map.of("test", source(text)), () -> {}).get("test");
    }
}
