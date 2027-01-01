package io.foliumprism.cli;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅以虚构内存数据验证两个独立发行物的协议兼容性。普通 JVM 对照不签发平台验收记录
 */
@Timeout(35)
class WorkerProtocolIT {

    @Test
    void stagedWorkerVerifiesMultipleReadOnlySlotsWithoutLeakingContent(@TempDir Path directory) throws Exception {
        ProbeDistributionIT.checkStagedJars();
        String secret = "password: synthetic_password";
        Slot java = slot("1", "JAVA", "😀\r\n" + "???".repeat(699048) + "AA");
        Slot config = slot("2", "YAML", secret + " ".repeat(256 * 1024 - secret.length()));
        Module module = new Module(UUID.randomUUID(), "module_" + "a".repeat(64), List.of(
                java, config, slot("3", "PROPERTIES", ""), slot("4", "JAVA", "\uFEFFclass Source {}")));
        assertEquals(2 * 1024 * 1024, java.content().remaining());
        assertFalse(module.toString().contains(secret));
        AtomicReference<Process> child = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> {
                Process process = start(directory);
                child.set(process);
                return process;
            }, (fromWorker, toWorker) -> WorkerProtocol.exchange(module, fromWorker, toWorker, () -> {}),
                    () -> {}, TimeUnit.SECONDS.toNanos(25), TimeUnit.SECONDS.toNanos(2), 0);
        }
        assertEquals(0, child.get().exitValue());
        try (java.util.stream.Stream<Path> contents = Files.list(directory)) {
            assertEquals(0, contents.count());
        }
    }

    @Test
    void stagedWorkerProjectsOnlyApprovedDeclarationsAcrossChunks(@TempDir Path directory) throws Exception {
        ProbeDistributionIT.checkStagedJars();
        String prefix = "#" + "a".repeat(96 * 1024 - 3) + "😀\r\nspring:\r\n  application:\r\n    ";
        Slot yaml = slot("1", "YAML", prefix + "name: 'products'# ignored\r\n");
        Slot properties = slot("2", "PROPERTIES", "\uFEFFspring\\.application.name = catalog\r\n");
        Slot empty = slot("3", "YAML", "other: value");
        Slot duplicate = slot("4", "YAML", "spring.application.name: a\nspring.application.name: b");
        Slot invalid = slot("5", "YAML", "spring: &anchor {}");
        Slot overlay = slot("e", "PROPERTIES", "spring.config.import=other");
        Slot expression = slot("6", "PROPERTIES", "spring.application.name=${missing:fallback}");
        Slot restricted = slot("7", "YAML", "spring.application.name: '${secret:synthetic_private}'");
        Slot flow = slot("8", "YAML", "spring:\n  {application: {other: it's, name: products}}");
        Slot marked = slot("9", "YAML", "---\n  spring.application.name: products\n");
        Slot bom = slot("b", "YAML", "\uFEFFspring.application: {name: products}");
        Slot bare = slot("c", "YAML", "{spring.application.name  }");
        Slot explicit = slot("d", "YAML", "spring: {application: {? name: products}}");
        Slot block = slot("f", "YAML", "? spring\n:\n  application:\n    name: products");
        Slot address = slot("a", "PROPERTIES", "spring.application.name=10.20.30.40");
        Module module = new Module(UUID.randomUUID(), "module_" + "a".repeat(64),
                List.of(slot("0", "JAVA", "class A {}"), yaml, properties, empty, duplicate, invalid,
                        expression, restricted, flow, marked, address, bom, bare, explicit, overlay, block), true);
        TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, 1);
        AtomicReference<Map<String, FileFingerprint>> staged = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> start(directory), (fromWorker, toWorker) ->
                    staged.set(WorkerProtocol.collect(module, fromWorker, toWorker, () -> {}, budget)),
                    () -> {}, TimeUnit.SECONDS.toNanos(25), TimeUnit.SECONDS.toNanos(2), 0);
        }
        Map<String, FileFingerprint> files = staged.get();
        assertEquals(15, files.size());
        assertEquals("products", files.get(block.fileId()).fields().getFirst().publicValue());
        assertEquals(ConfigIssue.OVERLAY, files.get(overlay.fileId()).issue());
        assertEquals("products", files.get(bom.fileId()).fields().getFirst().publicValue());
        assertEquals("products", files.get(explicit.fileId()).fields().getFirst().publicValue());
        assertEquals(ConfigIssue.EMPTY, files.get(bare.fileId()).issue());
        assertEquals("products", files.get(flow.fileId()).fields().getFirst().publicValue());
        assertEquals("products", files.get(marked.fileId()).fields().getFirst().publicValue());
        assertEquals(ConfigIssue.PRIVATE, files.get(address.fileId()).issue());
        FileFingerprint.Field field = files.get(yaml.fileId()).fields().getFirst();
        assertEquals("products", field.publicValue());
        assertEquals(prefix.length(), field.startUtf16());
        assertEquals(prefix.length() + "name: 'products'".length(), field.endUtf16());
        assertEquals("catalog", files.get(properties.fileId()).fields().getFirst().publicValue());
        assertTrue(files.get(empty.fileId()).fields().isEmpty());
        assertEquals(ConfigIssue.UNSAFE, files.get(invalid.fileId()).issue());
        assertEquals(ConfigIssue.DEFAULT, files.get(expression.fileId()).issue());
        assertEquals(ConfigIssue.PRIVATE, files.get(restricted.fileId()).issue());
        assertEquals(List.of(ProjectionState.CONFLICT, ProjectionState.CONFLICT),
                files.get(duplicate.fileId()).fields().stream().map(FileFingerprint.Field::state).toList());
        for (Slot slot : List.of(expression, restricted, duplicate)) {
            assertTrue(files.get(slot.fileId()).fields().stream().allMatch(item -> item.publicValue() == null));
        }
    }

    @Test
    void projectBindsAcrossFilesAndKeepsBrokenSlotsSeparate(@TempDir Path directory) throws Exception {
        String source = "\uFEFF/*😀*/\r\nclass A { void run(Box<String> b) {\r\n"
                + " b.find(1L); b.find(1L); b.find(Missing.id()); new Box<String>(); } }";
        Slot caller = slot("1", "JAVA", source);
        Slot target = slot("2", "JAVA", "@interface Marker { String[] value() default {}; } "
                + "class Box<T> { Box() {} void find(long id) {} void find(String id) {} }");
        Slot config = slot("3", "PROPERTIES", "spring.application.name=orders");
        Slot broken = slot("4", "JAVA", "class Bad {");
        Slot conflicts = slot("5", "JAVA", """
                class C {
                    void f() {} void f() {}
                    long id(Object o) { return 1; }
                    void take(long id) {}
                    void run() { f(); take(id(null)); Runnable later = () -> run(); }
                }
                """);
        List<Slot> slots = List.of(caller, config, broken, target, conflicts);
        for (List<Slot> order : List.of(slots, slots.reversed())) {
            Module module = Module.project(UUID.randomUUID(), "module_" + "a".repeat(64), order);
            AtomicReference<WorkerProtocol.Delivery> staged = new AtomicReference<>();
            try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
                WorkerProcess.run(resources, () -> start(directory), (fromWorker, toWorker) ->
                        staged.set(WorkerProtocol.analyze(module, fromWorker, toWorker, () -> {},
                                TaskBudget.defaults(), bytes -> true)), () -> {},
                        TimeUnit.SECONDS.toNanos(15), TimeUnit.SECONDS.toNanos(2), 0);
            }
            WorkerProtocol.Delivery result = staged.get();
            assertEquals("orders", result.projections().get(config.fileId()).fields().getFirst().publicValue());
            assertTrue(result.javaFacts().get(broken.fileId()).failed());
            List<JavaFacts.Call> uncertain = result.javaFacts().get(conflicts.fileId()).calls();
            assertEquals(List.of("BINDING_CONFLICT", "UNKNOWN_ARGUMENT", "UNKNOWN_ARGUMENT", "LAMBDA_BODY"),
                    uncertain.stream().map(JavaFacts.Call::reason).toList());
            assertEquals(2, uncertain.getFirst().targets().size());
            List<JavaFacts.Call> calls = result.javaFacts().get(caller.fileId()).calls();
            assertEquals(5, calls.size());
            for (int i = 0; i < 2; i++) {
                JavaFacts.Call call = calls.get(i);
                assertEquals("", call.reason());
                assertEquals(3, call.location().range().startLine());
                assertEquals(i == 0 ? source.indexOf("b.find") : source.lastIndexOf("b.find(1L)"),
                        call.location().range().startUtf16());
                JavaFacts.Target match = call.targets().getFirst();
                assertEquals(target.fileId(), match.file());
                assertEquals(List.of("long"), result.javaFacts().get(match.file()).declarations()
                        .get(match.declaration()).signature());
            }
            assertEquals("UNKNOWN_ARGUMENT", calls.get(2).reason());
            assertTrue(calls.get(3).targets().isEmpty());
            assertEquals("", calls.getLast().reason());
            assertEquals(SymbolKind.CONSTRUCTOR, result.javaFacts().get(target.fileId()).declarations()
                    .get(calls.getLast().targets().getFirst().declaration()).kind());
        }
    }

    @Test
    void mvcKeepsSourceEvidenceAcrossProcessesWithoutPublishingSensitiveValues(@TempDir Path directory)
            throws Exception {
        ProbeDistributionIT.checkStagedJars();
        String source = "\uFEFF" + """
                // 商品 🧭
                import org.springframework.stereotype.Controller; // 显式导入
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RequestMethod;
                import static org.springframework.web.bind.annotation.RequestMethod.POST;
                @Deprecated @Controller("aboutBean") // 组件名
                @RequestMapping("/products")
                class Products {
                    static final String ROOT = "/items";
                    @SuppressWarnings("unused") @RequestMapping(path = {ROOT + "/{id}", "/all"}, method = {RequestMethod.GET, POST},
                        headers = "Authorization=synthetic_private", params = Missing.FILTER) // 约束
                    void load() {}
                }
                """.replace("\n", "\r\n");
        Slot java = slot("1", "JAVA", source);
        Slot config = slot("2", "PROPERTIES", "spring.application.name=products");
        Slot sameName = slot("3", "JAVA", """
                package catalog;
                import org.springframework.web.bind.annotation.*;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.bind.annotation.GetMapping;
                class A { static final String ROOT = "/a"; }
                class B { static final String ROOT = "/b"; }
                @RestController @RequestMapping("/unknown") class Items {
                    @GetMapping(path = {A.ROOT, B.ROOT}, headers = "Host=10.0.0.1") void lookup() {}
                }
                """);
        Module module = Module.mvc(UUID.randomUUID(), "module_" + "a".repeat(64), List.of(java, config, sameName));
        AtomicReference<WorkerProtocol.Delivery> staged = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> start(directory), (fromWorker, toWorker) ->
                    staged.set(WorkerProtocol.analyze(module, fromWorker, toWorker, () -> {},
                            TaskBudget.defaults(), bytes -> true)), () -> {},
                    TimeUnit.SECONDS.toNanos(15), TimeUnit.SECONDS.toNanos(2), 0);
        }
        WorkerProtocol.Delivery result = staged.get();
        assertEquals("products", result.projections().get(config.fileId()).fields().getFirst().publicValue());
        JavaFacts facts = result.javaFacts().get(java.fileId());
        List<JavaFacts.Annotation> annotations = facts.annotations();
        assertEquals(List.of("Controller", "RequestMapping", "RequestMapping"),
                annotations.stream().map(JavaFacts.Annotation::name).toList());
        JavaFacts.Annotation controller = annotations.getFirst();
        assertEquals("import org.springframework.stereotype.Controller;", original(source, controller.imported()));
        assertEquals("@Controller(\"aboutBean\")", original(source, controller.location()));
        assertEquals(6, controller.location().range().startLine());
        assertEquals(1, controller.ordinal());
        assertTrue(controller.attributes().isEmpty());
        assertEquals("/products", annotations.get(1).attributes().getFirst().value());
        JavaFacts.Annotation method = annotations.getLast();
        assertEquals(1, method.ordinal());
        assertEquals("load", facts.declarations().get(method.declaration()).name());
        assertTrue(original(source, method.location()).endsWith("Missing.FILTER)"));
        List<JavaFacts.Attribute> attributes = method.attributes();
        assertEquals(List.of("path", "path", "method", "method", "headers", "params"),
                attributes.stream().map(JavaFacts.Attribute::key).toList());
        assertEquals(List.of("/items/{id}", "/all", "GET", "POST"),
                attributes.subList(0, 4).stream().map(JavaFacts.Attribute::value).toList());
        assertEquals("ROOT + \"/{id}\"", original(source, attributes.getFirst().location()));
        assertEquals(List.of("\"/items\"", "\"/{id}\""),
                attributes.getFirst().sources().stream().map(item -> original(source, item)).toList());
        assertNull(attributes.get(4).value());
        assertFalse(annotations.toString().contains("synthetic_private"));
        assertNull(attributes.getLast().value());
        assertTrue(attributes.getLast().sources().isEmpty());
        assertEquals("Missing.FILTER", original(source, attributes.getLast().location()));
        List<JavaFacts.Annotation> second = result.javaFacts().get(sameName.fileId()).annotations();
        assertEquals(List.of("RestController", "UNRESOLVED_MAPPING", "GetMapping"),
                second.stream().map(JavaFacts.Annotation::name).toList());
        List<JavaFacts.Attribute> paths = second.getLast().attributes();
        assertEquals("/a", paths.getFirst().value());
        assertEquals("/b", paths.get(1).value());
        assertTrue(paths.getLast().restricted());
        assertNull(paths.getLast().value());
    }

    @Test
    void feignKeepsClientAndMvcEvidenceWithoutPublishingAddressesOrDefaults(@TempDir Path directory)
            throws Exception {
        ProbeDistributionIT.checkStagedJars();
        String text = "\uFEFF" + """
                // 订单 🧭
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.PatchMapping;
                import org.springframework.web.bind.annotation.DeleteMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RequestMethod;
                import static org.springframework.web.bind.annotation.RequestMethod.OPTIONS;
                class Paths { static final String BASE = "/api"; }
                @Deprecated @FeignClient(name = "${catalog.name:synthetic_default}", contextId = "reader",
                    path = Paths.BASE + "/items", url = "https://synthetic_private.example.invalid")
                interface Client {
                    @PutMapping("/{id}") void replace();
                    @PatchMapping(path = Missing.PATH, headers = "Authorization=synthetic_header") void update();
                    @DeleteMapping("/{id}") void remove();
                    @RequestMapping(method = {RequestMethod.HEAD, OPTIONS,
                        org.springframework.web.bind.annotation.RequestMethod.TRACE, RequestMethod.QUERY}) void info();
                    @PutMapping default void local() {}
                }
                @org.springframework.cloud.openfeign.FeignClient(value = "catalog", url = Missing.URL)
                interface Dynamic {}
                @org.springframework.stereotype.Controller class Products { @PutMapping("/items") void save() {} }
                """.replace("\n", "\r\n");
        Slot java = slot("1", "JAVA", text);
        Slot config = slot("2", "PROPERTIES", "spring.application.name=orders");
        Slot sibling = slot("3", "JAVA", "@interface FeignClient {} @FeignClient interface Fake {}");
        Module module = Module.feign(UUID.randomUUID(), "module_" + "a".repeat(64), List.of(java, config, sibling));
        AtomicReference<WorkerProtocol.Delivery> staged = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> start(directory), (fromWorker, toWorker) ->
                    staged.set(WorkerProtocol.analyze(module, fromWorker, toWorker, () -> {},
                            TaskBudget.defaults(), bytes -> true)), () -> {},
                    TimeUnit.SECONDS.toNanos(15), TimeUnit.SECONDS.toNanos(2), 0);
        }
        WorkerProtocol.Delivery result = staged.get();
        assertEquals("orders", result.projections().get(config.fileId()).fields().getFirst().publicValue());
        assertTrue(result.javaFacts().get(sibling.fileId()).annotations().isEmpty());
        JavaFacts facts = result.javaFacts().get(java.fileId());
        List<JavaFacts.Annotation> items = facts.annotations();
        assertEquals(List.of("FeignClient", "PutMapping", "PatchMapping", "DeleteMapping", "RequestMapping",
                "FeignClient", "Controller", "PutMapping"), items.stream().map(JavaFacts.Annotation::name).toList());
        assertEquals(List.of("Client", "replace", "update", "remove", "info", "Dynamic", "Products", "save"),
                items.stream().map(item -> facts.declarations().get(item.declaration()).name()).toList());
        JavaFacts.Annotation client = items.getFirst();
        assertEquals(1, client.ordinal());
        assertEquals("import org.springframework.cloud.openfeign.FeignClient;", original(text, client.imported()));
        List<JavaFacts.Attribute> attributes = client.attributes();
        assertEquals(List.of("name", "contextId", "path", "url"), attributes.stream().map(JavaFacts.Attribute::key).toList());
        assertEquals(List.of("${catalog.name}", "reader", "/api/items"),
                attributes.subList(0, 3).stream().map(JavaFacts.Attribute::value).toList());
        assertEquals(List.of("\"/api\"", "\"/items\""),
                attributes.get(2).sources().stream().map(item -> original(text, item)).toList());
        assertTrue(attributes.getLast().restricted());
        assertNull(attributes.getLast().value());
        assertNull(items.get(2).attributes().getFirst().value());
        assertTrue(items.get(2).attributes().getLast().restricted());
        List<JavaFacts.Attribute> methods = items.get(4).attributes();
        assertEquals(List.of("HEAD", "OPTIONS", "TRACE"),
                methods.subList(0, 3).stream().map(JavaFacts.Attribute::value).toList());
        assertNull(methods.getLast().value());
        assertEquals("RequestMethod.QUERY", original(text, methods.getLast().location()));
        JavaFacts.Annotation dynamic = items.get(5);
        assertNull(dynamic.imported());
        assertEquals("catalog", dynamic.attributes().getFirst().value());
        assertNull(dynamic.attributes().getLast().value());
        assertFalse(dynamic.attributes().getLast().restricted());
        assertFalse(items.toString().contains("synthetic_"));
    }

    private static String original(String source, Location location) {
        return source.substring(location.range().startUtf16(), location.range().endUtf16());
    }

    private static Slot slot(String id, String kind, String content) {
        return new Slot("file_" + id.repeat(64), kind, UTF_8.encode(content));
    }

    private static Process start(Path directory) throws IOException {
        String name = java.io.File.separatorChar == '\\' ? "java.exe" : "java";
        String executable = Path.of(System.getProperty("java.home"), "bin", name).toString();
        String jars = Path.of(System.getProperty("probe.home"), "worker", "lib") + java.io.File.separator + "*";
        ProcessBuilder builder = new ProcessBuilder(executable, "-Xmx512m", "-XX:-UsePerfData", "-cp", jars,
                "io.foliumprism.worker.protocol.WorkerMain").directory(directory.toFile());
        builder.environment().clear();
        return builder.start();
    }
}
