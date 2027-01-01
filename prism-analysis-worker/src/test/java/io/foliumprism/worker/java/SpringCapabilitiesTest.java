package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static org.junit.jupiter.api.Assertions.*;

class SpringCapabilitiesTest {

    private static final String IMPORTS = """
            import org.springframework.cloud.openfeign.FeignClient;
            import org.springframework.web.bind.annotation.RestController;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.PostMapping;
            import org.springframework.web.bind.annotation.PutMapping;
            import org.springframework.web.bind.annotation.PatchMapping;
            import org.springframework.web.bind.annotation.DeleteMapping;
            import org.springframework.web.bind.annotation.RequestMapping;
            import org.springframework.web.bind.annotation.RequestMethod;
            """;

    @Test
    void fakeAnnotationsOnlyContributeDiagnosticsForTheirOwnCapability() {
        String mvc = "@interface RestController {} @RestController class Orders {}";
        String feign = "@interface FeignClient {} @FeignClient class Orders {}";
        for (String capability : List.of("SPRING_MVC", "OPEN_FEIGN")) {
            boolean controller = capability.equals("SPRING_MVC");
            JavaProjection active = project(controller ? mvc : feign, capability);
            assertEquals(List.of("UNRESOLVED_REFERENCE"), active.diagnostics());
            assertTrue(active.annotations().isEmpty());
            JavaProjection inactive = project(controller ? feign : mvc, capability);
            assertTrue(inactive.diagnostics().isEmpty());
            assertTrue(inactive.annotations().isEmpty());
        }
    }

    @Test
    void forgedMappingTypeInAnotherFileCannotImpersonateEitherCapability() {
        Map<String, ByteBuffer> files = Map.of(
                "input", source(IMPORTS + """
                        @RestController class Orders { @GetMapping void load() {} }
                        @FeignClient interface Client { @GetMapping void load(); }
                        """),
                "fake", source("package org.springframework.web.bind.annotation; public @interface GetMapping {}"));
        for (String capability : List.of("SPRING_MVC", "OPEN_FEIGN")) {
            JavaProjection projection = JavaProjection.read(files, () -> {}, Set.of("JAVA", capability)).get("input");
            assertEquals(List.of(capability.equals("SPRING_MVC") ? "Orders" : "Client"), owners(projection));
            assertTrue(projection.diagnostics().contains("UNRESOLVED_REFERENCE"));
        }
    }

    @Test
    void nestedTypesAndLocalInterfaceMethodsAreAssignedByTheirOwnDeclaration() {
        String text = IMPORTS + """
                @RestController class Orders {
                    @GetMapping void list() {}
                    @FeignClient interface Client {
                        @PostMapping void create();
                        @PostMapping static void local() {}
                        @PutMapping default void helper() {}
                        @PatchMapping private void change() {}
                        @RestController class Nested { @DeleteMapping void delete() {} }
                    }
                    @PutMapping void replace() {}
                }
                interface Plain { @GetMapping void skip(); }
                @other.FeignClient interface Fake { @GetMapping void skip(); }
                class Scope {
                    @interface FeignClient {}
                    @FeignClient interface Shadow { @GetMapping void skip(); }
                }
                """;
        JavaProjection mvc = project(text, "SPRING_MVC");
        JavaProjection feign = project(text, "OPEN_FEIGN");
        assertEquals(List.of("Orders", "list", "Nested", "delete", "replace"), owners(mvc));
        assertEquals(List.of("Client", "create"), owners(feign));
        JavaProjection all = FeignClientTest.project(text);
        assertEquals(List.of("Orders", "list", "Client", "create", "Nested", "delete", "replace"), owners(all));
        assertEquals(mvc.annotations(), all.annotations().stream()
                .filter(a -> a.capability().equals("SPRING_MVC")).toList());
        assertEquals(feign.annotations(), all.annotations().stream()
                .filter(a -> a.capability().equals("OPEN_FEIGN")).toList());
    }

    @Test
    void eitherCapabilityCanReadAllFiveShortcutsAndEightExplicitMethodsAlone() {
        String methods = """
                @GetMapping void get() BODY
                @PostMapping void post() BODY
                @PutMapping void put() BODY
                @PatchMapping void patch() BODY
                @DeleteMapping void delete() BODY
                @RequestMapping(method = {RequestMethod.GET, RequestMethod.HEAD, RequestMethod.POST,
                    RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS,
                    RequestMethod.TRACE}) void all() BODY
                """;
        String text = "\uFEFF// 🧭\r\n" + IMPORTS + "@RestController class Orders {"
                + methods.replace("BODY", "{}") + "} @FeignClient interface Client {"
                + methods.replace("BODY", ";") + "}";
        Map<String, ByteBuffer> files = Map.of("test", source(text));
        JavaProjection language = JavaProjection.read(files, () -> {}).get("test");
        for (String capability : List.of("SPRING_MVC", "OPEN_FEIGN")) {
            JavaProjection projection = project(text, capability);
            assertEquals(language.diagnostics(), projection.diagnostics());
            assertEquals(language.declarations(), projection.declarations());
            List<MvcAnnotation> items = projection.annotations();
            assertTrue(items.stream().allMatch(a -> capability.equals(a.capability())));
            assertEquals(List.of("GetMapping", "PostMapping", "PutMapping", "PatchMapping", "DeleteMapping",
                    "RequestMapping"), items.stream().skip(1).map(MvcAnnotation::annotation).toList());
            assertEquals(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE"),
                    items.getLast().attributes().stream().map(Attribute::leaves).map(List::getFirst)
                            .map(range -> text.substring(range.start(), range.end())).toList());
        }
    }

    private static List<String> owners(JavaProjection projection) {
        return projection.annotations().stream()
                .map(item -> projection.declarations().get(item.declaration()).name()).toList();
    }

    private static JavaProjection project(String text, String capability) {
        return JavaProjection.read(Map.of("test", source(text)), () -> {}, Set.of("JAVA", capability)).get("test");
    }
}
