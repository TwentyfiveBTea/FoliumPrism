package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.MvcAnnotation;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static org.junit.jupiter.api.Assertions.*;

class JavaCapabilitiesTest {

    private static final Map<String, ByteBuffer> FILES = Map.of("orders", source("""
            import org.springframework.cloud.openfeign.FeignClient;
            import org.springframework.web.bind.annotation.RestController;
            import org.springframework.web.bind.annotation.PutMapping;
            @RestController class Orders { @PutMapping void replace() {} }
            @FeignClient interface Client { @PutMapping void replace(); }
            """));

    @Test
    void javaAndFullCapabilitiesKeepCompatibilityEntryPointsAndOriginalCoordinates() {
        assertEquals(JavaProjection.read(FILES, () -> {}),
                JavaProjection.read(FILES, () -> {}, Set.of("JAVA", "CONFIG")));
        Map<String, JavaProjection> full = JavaProjection.read(FILES, () -> {},
                Set.of("JAVA", "SPRING_MVC", "OPEN_FEIGN"));
        assertEquals(JavaProjection.readFeign(FILES, () -> {}), full);
        List<MvcAnnotation> items = full.get("orders").annotations();
        assertEquals(List.of("SPRING_MVC", "SPRING_MVC", "OPEN_FEIGN", "OPEN_FEIGN"),
                items.stream().map(MvcAnnotation::capability).toList());
        assertEquals(List.of(0, 1, 2, 3), items.stream().map(MvcAnnotation::declaration).toList());
        assertEquals(List.of(items.getFirst()),
                JavaProjection.readMvc(FILES, () -> {}).get("orders").annotations());
    }

    @Test
    void legacyAnnotationConstructorKeepsDirectMarkerOwnership() {
        assertEquals("OPEN_FEIGN", new MvcAnnotation(0, "FeignClient", 0, 12, null, List.of()).capability());
        assertEquals("SPRING_MVC", new MvcAnnotation(0, "GetMapping", 0, 11, null, List.of()).capability());
    }

    @Test
    void javaEntryRejectsUnknownCapabilitiesAndMissingLanguage() {
        for (Set<String> profile : List.of(Set.of("JAVA", "OTHER"), Set.of("SPRING_MVC"), Set.of("CONFIG"))) {
            assertThrows(IllegalArgumentException.class, () -> JavaProjection.read(FILES, () -> {}, profile));
        }
    }
}
