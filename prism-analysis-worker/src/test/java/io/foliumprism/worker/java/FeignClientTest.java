package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Attribute;
import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import io.foliumprism.worker.java.JavaProjection.Range;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static org.junit.jupiter.api.Assertions.*;

class FeignClientTest {

    private static final String CLIENT = "org.springframework.cloud.openfeign.FeignClient";
    private static final String IMPORT = "import " + CLIENT + ";";

    @Test
    void onlyDirectInterfaceAnnotationsWithUnambiguousOriginIdentifyClients() {
        String text = "\uFEFF// 接口 🧭\r\n" + IMPORT + "\r\n"
                + "@Deprecated @FeignClient interface Orders {}\r\n"
                + "class Group { @" + CLIENT + " interface Products {} }";
        JavaProjection result = project(text);
        List<MvcAnnotation> clients = result.annotations();
        assertEquals(List.of("Orders", "Products"), clients.stream()
                .map(item -> result.declarations().get(item.declaration()).name()).toList());
        Range origin = clients.getFirst().source();
        assertEquals(IMPORT, text.substring(origin.start(), origin.end()));
        assertNull(clients.getLast().source());
        assertEquals(List.of("@FeignClient", "@" + CLIENT),
                clients.stream().map(item -> text.substring(item.start(), item.end())).toList());
        for (String sample : List.of("@FeignClient interface Orders {}",
                "import other.FeignClient; @FeignClient interface Orders {}",
                "import org.springframework.cloud.openfeign.*; @FeignClient interface Orders {}",
                IMPORT + "import other.FeignClient; @FeignClient interface Orders {}",
                IMPORT + "@interface FeignClient {} @FeignClient interface Orders {}",
                IMPORT + "class Group { @interface FeignClient {} @FeignClient interface Orders {} }",
                IMPORT + "@FeignClient @interface Orders {}",
                IMPORT + "@FeignClient class Orders {}",
                IMPORT + "@FeignClient @FeignClient interface Orders {}")) {
            JavaProjection skipped = project(sample);
            assertFalse(skipped.failed(), sample);
            assertTrue(skipped.annotations().isEmpty(), sample);
            assertTrue(skipped.diagnostics().contains("UNRESOLVED_REFERENCE"), sample);
        }
    }

    @Test
    void mvcDoesNotInterpretFeignClientNamesEvenForDiagnostics() {
        String text = "@interface FeignClient {} @FeignClient interface Orders {}";
        JavaProjection mvc = MvcAnnotationTest.project(text);
        assertTrue(mvc.annotations().isEmpty());
        assertTrue(mvc.diagnostics().isEmpty());
        assertTrue(project(text).diagnostics().contains("UNRESOLVED_REFERENCE"));
    }

    @Test
    void explicitImportWinsOverSiblingFileButModuleCannotSupplyFrameworkType() {
        String client = "package orders;" + IMPORT + " @FeignClient interface Orders {}";
        Map<String, JavaProjection> siblings = JavaProjection.readFeign(Map.of(
                "client", source(client), "sibling", source("package orders; @interface FeignClient {}"),
                "local", source("package orders; @FeignClient interface Local {}")), () -> {});
        assertEquals(1, siblings.get("client").annotations().size());
        assertTrue(siblings.get("local").annotations().isEmpty());
        JavaProjection forged = JavaProjection.readFeign(Map.of(
                "client", source(client + " @" + CLIENT + " interface Products {}"),
                "forged", source("package org.springframework.cloud.openfeign; public @interface FeignClient {}")),
                () -> {}).get("client");
        assertTrue(forged.annotations().isEmpty());
        assertTrue(forged.diagnostics().contains("UNRESOLVED_REFERENCE"));
    }

    @Test
    void clientAttributesAreScalarAndKeepSameFileConstantSourcesInEvaluationOrder() {
        String text = IMPORT + """
                class Values { static final String ROOT = "/items"; }
                @FeignClient(name = "catalog", value = "${catalog.name}", contextId = "read",
                    path = Values.ROOT + "/{id}", url = Missing.URL, fallback = Other.class, method = "unknown")
                interface Products {}
                @FeignClient("orders") interface Orders {}
                @FeignClient(name = "a", name = "b", value = {"c"}, path = {}, url = {"u", "v"})
                interface Broken {}
                """;
        List<MvcAnnotation> clients = project(text).annotations();
        List<Attribute> attributes = clients.getFirst().attributes();
        assertEquals(List.of("name", "value", "contextId", "path", "url"),
                attributes.stream().map(Attribute::key).toList());
        assertEquals(List.of("STRING", "STRING", "STRING", "STRING", "UNKNOWN"),
                attributes.stream().map(Attribute::form).toList());
        assertEquals(List.of("\"/items\"", "\"/{id}\""), attributes.get(3).leaves().stream()
                .map(item -> text.substring(item.start(), item.end())).toList());
        assertTrue(attributes.getLast().leaves().isEmpty());
        Attribute value = clients.get(1).attributes().getFirst();
        assertEquals("value", value.key());
        assertEquals("\"orders\"", text.substring(value.start(), value.end()));
        List<Attribute> invalid = clients.getLast().attributes();
        assertEquals(List.of("\"a\"", "\"b\"", "{\"c\"}", "{}", "{\"u\", \"v\"}"), invalid.stream()
                .map(item -> text.substring(item.start(), item.end())).toList());
        assertTrue(invalid.stream().allMatch(item -> item.form().equals("UNKNOWN") && item.leaves().isEmpty()));
    }

    static JavaProjection project(String text) {
        return JavaProjection.readFeign(Map.of("test", source(text)), () -> {}).get("test");
    }
}
