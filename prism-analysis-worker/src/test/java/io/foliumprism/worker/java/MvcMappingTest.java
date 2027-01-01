package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import io.foliumprism.worker.java.JavaProjection.Range;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static io.foliumprism.worker.java.MvcAnnotationTest.project;
import static org.junit.jupiter.api.Assertions.*;

class MvcMappingTest {

    private static final String IMPORTS = """
            import org.springframework.web.bind.annotation.RequestMapping;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.PostMapping;
            import org.springframework.web.bind.annotation.RequestMethod;
            import static org.springframework.web.bind.annotation.RequestMethod.POST;
            """;

    @Test
    void extendedShortcutsUseNegotiatedCapabilityWithoutChangingLegacyFrames() {
        String text = """
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.DeleteMapping;
                @FeignClient("orders") interface Client { @PutMapping void ignored(); }
                @org.springframework.stereotype.Controller class Orders {
                    @PutMapping("/orders") void replace() {}
                    @DeleteMapping("/orders") void remove() {}
                    @org.springframework.web.bind.annotation.PatchMapping("/orders") void update() {}
                    @other.DeleteMapping void skip() {}
                }
                """;
        assertEquals(List.of("Controller"), project(text).annotations().stream()
                .map(MvcAnnotation::annotation).toList());
        assertEquals(List.of("FeignClient", "PutMapping", "Controller", "PutMapping", "DeleteMapping", "PatchMapping"),
                FeignClientTest.project(text).annotations().stream().map(MvcAnnotation::annotation).toList());
    }

    @Test
    void methodMappingsKeepConditionsAndEnumLeavesWithoutInferringMissingMethods() {
        String text = IMPORTS + """
                class Products {
                    @RequestMapping(path = "/list", method = {RequestMethod.GET, POST,
                        org.springframework.web.bind.annotation.RequestMethod.PATCH},
                        params = {"page", "!debug"}, headers = "X-Mode=detail",
                        consumes = {}, produces = "application/json")
                    void list() {}
                    @GetMapping("/{id}") void load(int id) {}
                    @PostMapping(path = "/create") void create() {}
                    @RequestMapping void any() {}
                    void skip() {}
                }
                """;
        JavaProjection result = project(text);
        List<MvcAnnotation> items = result.annotations();
        assertEquals(List.of("RequestMapping", "GetMapping", "PostMapping", "RequestMapping"),
                items.stream().map(MvcAnnotation::annotation).toList());
        assertEquals(List.of("list", "load", "create", "any"),
                items.stream().map(item -> result.declarations().get(item.declaration()).name()).toList());
        assertTrue(items.getLast().attributes().isEmpty());
        List<Attribute> attributes = items.getFirst().attributes();
        assertEquals(List.of("path", "method", "method", "method", "params", "params", "headers",
                "consumes", "produces"), attributes.stream().map(Attribute::key).toList());
        assertEquals(List.of("STRING", "METHOD", "METHOD", "METHOD", "STRING", "STRING", "STRING",
                "EMPTY", "STRING"), attributes.stream().map(Attribute::form).toList());
        assertEquals(List.of("GET", "POST", "PATCH"), attributes.subList(1, 4).stream()
                .map(item -> literal(text, item.leaves().getFirst())).toList());
        assertEquals("{}", text.substring(attributes.get(7).start(), attributes.get(7).end()));
        assertEquals("\"/{id}\"", literal(text, items.get(1).attributes().getFirst().leaves().getFirst()));
    }

    @Test
    void constantReferencesAndConcatenationPointToOriginalLiteralsButDynamicValuesStayUnknown() {
        String text = IMPORTS + """
                class Routes { static final String ROOT = "/api"; }
                class Products {
                    static final String ITEMS = Routes.ROOT + "/items";
                    static String mutable = "/mutable";
                    @RequestMapping(value = {ITEMS + "/{id}", Routes.ROOT, "/a" + "/b"},
                        path = "/different", params = {mutable, load(), Missing.VALUE}, method = Other.GET)
                    void show() {}
                    String load() { return "/runtime"; }
                }
                """;
        List<Attribute> values = project(text).annotations().getFirst().attributes();
        assertEquals(List.of("STRING", "STRING", "STRING", "STRING", "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN"),
                values.stream().map(Attribute::form).toList());
        assertEquals(List.of("value", "value", "value", "path", "params", "params", "params", "method"),
                values.stream().map(Attribute::key).toList());
        assertEquals(List.of("\"/api\"", "\"/items\"", "\"/{id}\""),
                values.getFirst().leaves().stream().map(range -> literal(text, range)).toList());
        assertEquals(List.of("\"/a\"", "\"/b\""),
                values.get(2).leaves().stream().map(range -> literal(text, range)).toList());
        assertTrue(values.subList(4, 8).stream().allMatch(value -> value.leaves().isEmpty()));
    }

    @Test
    void ambiguousAndShadowedEnumsAndForeignConstantsStayUnknown() {
        for (String text : List.of(
                IMPORTS + "import other.RequestMethod; class Sample { @RequestMapping(method=RequestMethod.GET) void load() {} }",
                IMPORTS + "class Sample { enum RequestMethod { GET } @RequestMapping(method=RequestMethod.GET) void load() {} }",
                IMPORTS + "class Sample { static int POST; @RequestMapping(method=POST) void load() {} }",
                IMPORTS + "class Sample { @RequestMapping(method=RequestMethod.OTHER) void load() {} }",
                IMPORTS + "class Sample { @RequestMapping(method=GET) void load() {} }",
                IMPORTS + "class Sample { @GetMapping(Paths.ROOT) void load() {} }")) {
            JavaProjection result = JavaProjection.readMvc(Map.of("test", source(text),
                    "paths", source("class Paths { static final String ROOT = \"/items\"; }")), () -> {}).get("test");
            Attribute item = result.annotations().getFirst().attributes().getFirst();
            assertEquals("UNKNOWN", item.form(), text);
            assertTrue(item.leaves().isEmpty());
        }
    }

    @Test
    void literalAndEnumLeavesNeverIncludeGroupingParentheses() {
        String text = IMPORTS + """
                class Sample {
                    @RequestMapping(value=("/items"), method=(POST)) void load() {}
                }
                """;
        List<Attribute> items = project(text).annotations().getFirst().attributes();
        assertEquals(List.of("UNKNOWN", "UNKNOWN"), items.stream().map(Attribute::form).toList());
        assertTrue(items.stream().allMatch(item -> item.leaves().isEmpty()));
    }

    @Test
    void duplicateMembersCannotBecomeAValidArray() {
        String text = IMPORTS + """
                class Sample {
                    @RequestMapping(path="/a", method=RequestMethod.GET, path="/b") void load() {}
                }
                """;
        List<Attribute> items = project(text).annotations().getFirst().attributes();
        assertEquals(List.of("UNKNOWN", "METHOD", "UNKNOWN"), items.stream().map(Attribute::form).toList());
        assertEquals(List.of("\"/a\"", "RequestMethod.GET", "\"/b\""),
                items.stream().map(item -> text.substring(item.start(), item.end())).toList());
    }

    private static String literal(String text, Range range) {
        return text.substring(range.start(), range.end());
    }
}
