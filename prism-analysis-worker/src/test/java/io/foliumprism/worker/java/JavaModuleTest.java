package io.foliumprism.worker.java;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.worker.java.JavaMemoryTest.source;
import static org.junit.jupiter.api.Assertions.*;

class JavaModuleTest {

    private static final Map<String, ByteBuffer> FILES = Map.of(
            "a", source("class Api { void find() {} }"),
            "b", source("class Broken { void bad( }"),
            "c", source("class Use { void load(Api api) { api.find(); } }"));

    @Test
    void eachExtractorReceivesTheSameBoundUnitAfterSyntaxRecovery() {
        AtomicReference<JavaSource> current = new AtomicReference<>();
        List<String> seen = new ArrayList<>();
        JavaExtractor first = (source, result) -> assertNull(current.getAndSet(source));
        JavaExtractor second = (source, result) -> {
            assertSame(current.getAndSet(null), source);
            seen.add(source.file);
            assertNotNull(source.unit.types[0].binding);
            if (source.file.equals("c")) {
                assertEquals(List.of(new JavaProjection.Target("a", 1)),
                        source.language.calls().getFirst().targets());
            }
        };
        Events events = new Events();
        Map<String, JavaProjection> results = JavaModule.read(FILES, () -> {}, List.of(first, second), events);
        assertEquals(List.of("a", "b", "c"), events.parsed);
        assertEquals(List.of("a", "c"), events.bound);
        assertEquals(1, events.closed);
        assertTrue(results.get("b").failed());
        assertEquals(List.of("a", "c"), seen);
        assertNull(current.get());
        assertTrue(JavaProjection.read(Map.of("c", FILES.get("c")), () -> {})
                .get("c").calls().getFirst().targets().isEmpty());
    }

    @Test
    void everyProfileParsesAndBindsOncePerValidFileInOneModule() {
        for (Set<String> capabilities : List.of(Set.of("JAVA"), Set.of("JAVA", "SPRING_MVC"),
                Set.of("JAVA", "OPEN_FEIGN"), Set.of("JAVA", "OPEN_FEIGN", "SPRING_MVC"))) {
            Events events = new Events();
            Map<String, JavaProjection> result = JavaModule.read(FILES, () -> {},
                    JavaExtractor.select(capabilities), events);
            assertEquals(List.of("a", "b", "c"), events.parsed);
            assertEquals(List.of("a", "c"), events.bound);
            assertEquals(1, events.closed);
            assertEquals(List.of(new JavaProjection.Target("a", 1)), result.get("c").calls().getFirst().targets());
        }
    }

    @Test
    void testOnlyExtractorCanBeRegisteredWithoutChangingTheParser() {
        List<String> files = new ArrayList<>();
        JavaExtractor sample = (source, result) -> {
            files.add(source.file);
            if (!source.language.calls().isEmpty()) {
                result.unresolved();
            }
        };
        Map<String, JavaExtractor> registered = Map.of("SAMPLE", sample);
        Map<String, JavaProjection> language = JavaModule.read(FILES, () -> {},
                JavaExtractor.select(Set.of("JAVA"), registered));
        assertTrue(files.isEmpty());
        Map<String, JavaProjection> actual = JavaModule.read(FILES, () -> {},
                JavaExtractor.select(Set.of("JAVA", "SAMPLE"), registered));
        assertEquals(List.of("a", "c"), files);
        assertEquals(language.get("a"), actual.get("a"));
        assertEquals(language.get("b"), actual.get("b"));
        assertTrue(language.get("c").diagnostics().isEmpty());
        assertEquals(List.of("UNRESOLVED_REFERENCE"), actual.get("c").diagnostics());
        assertEquals(language.get("c").calls(), actual.get("c").calls());
    }

    @Test
    void cleanupRunsWhenInterruptedOrAnExtractorFails() {
        Events cancelled = new Events();
        assertThrows(CancellationException.class, () -> JavaModule.read(FILES, () -> {
            if (!cancelled.parsed.isEmpty()) {
                throw new CancellationException();
            }
        }, List.of(), cancelled));
        assertEquals(1, cancelled.closed);
        Events failed = new Events();
        IllegalStateException failure = new IllegalStateException();
        JavaExtractor extractor = (source, result) -> { throw failure; };
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> JavaModule.read(FILES, () -> {}, List.of(extractor), failed)));
        assertEquals(1, failed.closed);
    }

    static final class Events implements JavaModule.Observer {

        final List<String> parsed = new ArrayList<>();
        final List<String> bound = new ArrayList<>();
        int closed;

        @Override
        public void parsed(String file) {
            parsed.add(file);
        }

        @Override
        public void bound(String file) {
            bound.add(file);
        }

        @Override
        public void closed() {
            closed++;
        }
    }
}
