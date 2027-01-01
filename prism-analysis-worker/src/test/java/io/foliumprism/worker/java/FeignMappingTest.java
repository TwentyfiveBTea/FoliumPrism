package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.foliumprism.worker.java.FeignClientTest.project;
import static org.junit.jupiter.api.Assertions.*;

class FeignMappingTest {

    private static final String IMPORTS = """
            import org.springframework.cloud.openfeign.FeignClient;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.PostMapping;
            import org.springframework.web.bind.annotation.PutMapping;
            import org.springframework.web.bind.annotation.DeleteMapping;
            import org.springframework.web.bind.annotation.RequestMapping;
            import org.springframework.web.bind.annotation.RequestMethod;
            """;

    @Test
    void clientMethodsKeepPathsConditionsAndOnlySupportedExplicitEnumLiterals() {
        String text = IMPORTS + """
                @FeignClient("catalog") interface Products {
                    @GetMapping("/items") void read();
                    @PostMapping("/items") void create();
                    @PutMapping("/items/{id}") void replace();
                    @DeleteMapping("/items/{id}") void remove();
                    @org.springframework.web.bind.annotation.PatchMapping("/items/{id}") void update();
                    @RequestMapping(value = {"/items", Missing.PATH}, method = {RequestMethod.GET, RequestMethod.HEAD,
                        RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE,
                        RequestMethod.OPTIONS, RequestMethod.TRACE, RequestMethod.QUERY}, params = "mode=compact",
                        headers = {"X-Mode=compact", Missing.H}, consumes = {}, produces = "application/json")
                    void list();
                    @RequestMapping void unspecified();
                }
                """;
        JavaProjection result = project(text);
        List<MvcAnnotation> items = result.annotations();
        assertEquals(List.of("FeignClient", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping",
                "PatchMapping", "RequestMapping", "RequestMapping"), items.stream().map(MvcAnnotation::annotation).toList());
        assertEquals(List.of("Products", "read", "create", "replace", "remove", "update", "list", "unspecified"),
                items.stream().map(item -> result.declarations().get(item.declaration()).name()).toList());
        List<Attribute> values = items.get(6).attributes();
        assertEquals(List.of("STRING", "UNKNOWN", "METHOD", "METHOD", "METHOD", "METHOD", "METHOD", "METHOD",
                "METHOD", "METHOD", "UNKNOWN", "STRING", "STRING", "UNKNOWN", "EMPTY", "STRING"),
                values.stream().map(Attribute::form).toList());
        assertEquals(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE"),
                values.subList(2, 10).stream().map(value -> value.leaves().getFirst())
                        .map(range -> text.substring(range.start(), range.end())).toList());
        assertTrue(items.getLast().attributes().isEmpty());
    }

    @Test
    void unresolvedClientTypePrefixPreventsRequestsButForeignAnnotationDoesNot() {
        String text = """
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.*;
                import org.springframework.web.bind.annotation.GetMapping;
                @FeignClient("catalog") @RequestMapping("/prefix")
                interface Broken { @GetMapping void incomplete(); }
                @FeignClient("orders") @other.RequestMapping
                interface Orders { @GetMapping void complete(); }
                """;
        JavaProjection result = project(text);
        assertEquals(List.of("Broken", "Orders", "complete"), result.annotations().stream()
                .map(item -> result.declarations().get(item.declaration()).name()).toList());
        assertTrue(result.diagnostics().contains("UNRESOLVED_REFERENCE"));
    }

    @Test
    void localBodiesOrdinaryInterfacesAndInvalidClientPrefixesNeverSupplyRequests() {
        String text = IMPORTS + """
                interface Parent { @GetMapping void inherited(); }
                @FeignClient("catalog") interface Products extends Parent {
                    @GetMapping default void local() {}
                    @PostMapping static void create() {}
                    @PutMapping private void helper() {}
                    @other.DeleteMapping void other();
                    @GetMapping void direct();
                    interface Nested { @DeleteMapping void ignore(); }
                }
                @RequestMapping("/bad") @FeignClient("invalid") interface Broken {
                    @GetMapping void incomplete();
                }
                @other.FeignClient interface Fake { @GetMapping void skip(); }
                """;
        JavaProjection result = project(text);
        assertFalse(result.failed());
        assertTrue(result.diagnostics().contains("UNRESOLVED_REFERENCE"));
        assertEquals(List.of("Products", "direct", "Broken"), result.annotations().stream()
                .map(item -> result.declarations().get(item.declaration()).name()).toList());
        assertTrue(MvcAnnotationTest.project(text).annotations().isEmpty());
    }
}
