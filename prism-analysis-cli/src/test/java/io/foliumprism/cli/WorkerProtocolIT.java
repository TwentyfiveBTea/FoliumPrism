package io.foliumprism.cli;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅以虚构内存数据验证两个独立发行物的协议兼容性。普通 JVM 对照不签发平台验收记录
 */
@Timeout(35)
class WorkerProtocolIT {

    /**
     * 对同一批混合槽位分别派发四项能力的全部子集
     * 两种框架各自只补 Java，故 16 个请求对应 10 种实际组合
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "", "JAVA", "SPRING_MVC", "JAVA SPRING_MVC",
            "OPEN_FEIGN", "JAVA OPEN_FEIGN", "SPRING_MVC OPEN_FEIGN", "JAVA SPRING_MVC OPEN_FEIGN",
            "CONFIG", "CONFIG JAVA", "CONFIG SPRING_MVC", "CONFIG JAVA SPRING_MVC",
            "CONFIG OPEN_FEIGN", "CONFIG JAVA OPEN_FEIGN", "CONFIG SPRING_MVC OPEN_FEIGN",
            "CONFIG JAVA SPRING_MVC OPEN_FEIGN"
    })
    void prismLinkIsolatesMixedInputsByRequestedCapabilities(String ids, @TempDir Path directory) throws Exception {
        ProbeDistributionIT.checkStagedJars();
        Set<String> requested = ids.isEmpty() ? Set.of() : Set.of(ids.split(" "));
        boolean mvc = requested.contains("SPRING_MVC");
        boolean feign = requested.contains("OPEN_FEIGN");
        Set<String> expected = new HashSet<>(requested);
        if (mvc || feign) {
            expected.add("JAVA");
        }
        AnalysisPlan plan = AnalysisPlan.request(requested);
        assertEquals(expected, plan.enabled());

        Slot mixed = slot("1", "JAVA", """
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;
                @FeignClient(name = "catalog")
                interface Client { @GetMapping("/items") void find(); }
                @RestController
                class Products { @GetMapping("/items") void read() {} }
                """);
        Slot config = slot("2", "PROPERTIES", "spring.application.name=orders");
        Slot caller = slot("3", "JAVA", "class Orders { void load(Client client) { client.find(); } }");
        Slot broken = slot("4", "JAVA", "class Bad {");
        Slot invalid = slot("5", "YAML", "spring: &anchor {}");
        List<Slot> slots = List.of(mixed, config, caller, broken, invalid);
        String moduleId = "module_" + "a".repeat(64);
        WorkerProtocol.Delivery result = analyze(directory, Module.prismLink(UUID.randomUUID(), moduleId, slots, plan));
        if (requested.contains("CONFIG")) {
            assertEquals(Set.of(config.fileId(), invalid.fileId()), result.projections().keySet());
            assertEquals("orders", result.projections().get(config.fileId()).fields().getFirst().publicValue());
            assertEquals(ConfigIssue.UNSAFE, result.projections().get(invalid.fileId()).issue());
        } else {
            assertTrue(result.projections().isEmpty());
        }
        if (!expected.contains("JAVA")) {
            assertTrue(result.javaFacts().isEmpty());
            return;
        }
        assertEquals(Set.of(mixed.fileId(), caller.fileId(), broken.fileId()), result.javaFacts().keySet());
        assertTrue(result.javaFacts().get(broken.fileId()).failed());
        JavaFacts facts = result.javaFacts().get(mixed.fileId());
        JavaFacts.Call call = result.javaFacts().get(caller.fileId()).calls().getFirst();
        assertEquals("", call.reason());
        JavaFacts.Target target = call.targets().getFirst();
        assertEquals(mixed.fileId(), target.file());
        assertEquals("find", facts.declarations().get(target.declaration()).name());
        List<String> annotations = new ArrayList<>();
        if (feign) {
            annotations.addAll(List.of("Client.FeignClient", "find.GetMapping"));
        }
        if (mvc) {
            annotations.addAll(List.of("Products.RestController", "read.GetMapping"));
        }
        assertEquals(annotations, facts.annotations().stream()
                .map(item -> facts.declarations().get(item.declaration()).name() + "." + item.name()).toList());
        if (requested.size() == 4) {
            WorkerProtocol.Delivery legacy = analyze(directory, Module.feign(UUID.randomUUID(), moduleId, slots));
            assertEquals(legacy.javaFacts().keySet(), result.javaFacts().keySet());
            legacy.javaFacts().forEach((file, old) -> assertJavaFacts(file, old, result.javaFacts().get(file)));
            for (Slot slot : List.of(config, invalid)) {
                FileFingerprint old = legacy.projections().get(slot.fileId());
                FileFingerprint current = result.projections().get(slot.fileId());
                assertEquals(old.kind(), current.kind());
                assertEquals(old.issue(), current.issue());
                assertEquals(old.fields(), current.fields());
                assertEquals(old.digest(), current.digest());
                assertEquals(old.byteLength(), current.byteLength());
                for (FileFingerprint.Field field : old.fields()) {
                    assertEquals(old.range(field.ordinal()), current.range(field.ordinal()));
                }
            }
        }
    }

    /**
     * 两次交付分别核验并创建位置对象，逐项比较有序事实及其证据值
     */
    private static void assertJavaFacts(String file, JavaFacts expected, JavaFacts actual) {
        assertEquals(expected.failed(), actual.failed());
        assertEquals(expected.diagnostics(), actual.diagnostics());
        assertRows(expected.declarations(), actual.declarations(), (left, right) -> {
            assertEquals(left.kind(), right.kind());
            assertEquals(left.owner(), right.owner());
            assertEquals(left.name(), right.name());
            assertEquals(left.signature(), right.signature());
            assertEquals(left.binding(), right.binding());
            assertLocation(file, left.location(), right.location());
        });
        assertRows(expected.calls(), actual.calls(), (left, right) -> {
            assertEquals(left.caller(), right.caller());
            assertEquals(left.anchor(), right.anchor());
            assertEquals(left.ordinal(), right.ordinal());
            assertEquals(left.receiver(), right.receiver());
            assertEquals(left.name(), right.name());
            assertEquals(left.arguments(), right.arguments());
            assertEquals(left.reason(), right.reason());
            assertEquals(left.targets(), right.targets());
            assertLocation(file, left.location(), right.location());
        });
        assertRows(expected.annotations(), actual.annotations(), (left, right) -> {
            assertEquals(left.declaration(), right.declaration());
            assertEquals(left.name(), right.name());
            assertEquals(left.ordinal(), right.ordinal());
            assertLocation(file, left.location(), right.location());
            assertLocation(file, left.imported(), right.imported());
            assertRows(left.attributes(), right.attributes(), (attribute, other) -> {
                assertEquals(attribute.key(), other.key());
                assertEquals(attribute.value(), other.value());
                assertEquals(attribute.restricted(), other.restricted());
                assertLocation(file, attribute.location(), other.location());
                assertRows(attribute.sources(), other.sources(), (a, b) -> assertLocation(file, a, b));
            });
        });
    }

    private static <T> void assertRows(List<T> expected, List<T> actual, BiConsumer<T, T> compare) {
        assertEquals(expected.size(), actual.size());
        for (int index = 0; index < expected.size(); index++) {
            compare.accept(expected.get(index), actual.get(index));
        }
    }

    private static void assertLocation(String file, Location expected, Location actual) {
        if (expected == null || actual == null) {
            assertSame(expected, actual);
            return;
        }
        // 为两次核验赋予相同的证据归属，比较真实来源、文件标识、指纹、行号与偏移
        SourceEvidence left = expected.evidence(file, "comparison", 0);
        SourceEvidence right = actual.evidence(file, "comparison", 0);
        assertEquals(left.origin(), right.origin());
        assertEquals(left.location(), right.location());
    }

    @Test
    void verifiesNestedClientsAndSubsequentMethodsInAnAnnotatedRecord(@TempDir Path directory) throws Exception {
        String source = """
                package catalog;
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;
                @RestController
                record Items(@SuppressWarnings({"unused", "deprecation"}) String name) {
                    @FeignClient(name = "orders")
                    interface Client {
                        @GetMapping("/orders") void fetch();
                    }
                    @GetMapping("/items") void list() {}
                }
                """;
        Slot slot = slot("1", "JAVA", source);
        Module module = Module.prismLink(UUID.randomUUID(), "module_" + "a".repeat(64), List.of(slot),
                AnalysisPlan.request(Set.of("SPRING_MVC", "OPEN_FEIGN")));
        JavaFacts facts = analyze(directory, module).javaFacts().get(slot.fileId());
        assertFalse(facts.failed());
        assertEquals(List.of("RestController", "FeignClient", "GetMapping", "GetMapping"),
                facts.annotations().stream().map(JavaFacts.Annotation::name).toList());
        assertEquals(List.of("catalog.Items.Client", "catalog.Items"), facts.annotations().stream()
                .filter(item -> item.name().equals("GetMapping"))
                .map(item -> facts.declarations().get(item.declaration()).owner()).toList());
    }

    /**
     * 首尾两个 Java 文件需要在同一类型环境中解析，不能按旧文件额度拆成两次交接
     */
    @Test
    void prismLinkPreservesCallsAcrossTwentyThousandSlots(@TempDir Path directory) throws Exception {
        ProbeDistributionIT.checkStagedJars();
        Slot caller = slot("0", "JAVA", "class Orders { void load(Products products) { products.read(); } }");
        Slot target = slot("f", "JAVA", "class Products { void read() {} }");
        Slot broken = slot("a", "JAVA", "class Broken {");
        Slot invalid = slot("b", "JAVA", "class Invalid {");
        List<Slot> slots = new ArrayList<>();
        slots.add(caller);
        slots.add(broken);
        for (int i = 1; i <= 19_996; i++) {
            slots.add(new Slot("file_%064x".formatted(i), "JAVA", UTF_8.encode("class Item" + i + " {}")));
        }
        slots.add(invalid);
        slots.add(target);
        Module module = Module.prismLink(UUID.randomUUID(), "module_" + "1".repeat(64), slots,
                AnalysisPlan.forTask(true));
        TaskBudget budget = TaskBudget.authorized(Map.of(ResourceLimit.FILES, 20_000L))
                .with(ResourceLimit.DIAGNOSTICS, 1);
        WorkerProtocol.Delivery result = analyze(directory, module, budget);
        assertEquals(20_000, result.javaFacts().size());
        assertTrue(result.javaFacts().get(broken.fileId()).failed());
        assertTrue(result.javaFacts().get(invalid.fileId()).failed());
        assertEquals(2, result.javaFacts().values().stream().filter(JavaFacts::failed).count());
        JavaFacts.Call call = result.javaFacts().get(caller.fileId()).calls().getFirst();
        assertEquals("", call.reason());
        assertEquals(1, call.targets().size());
        JavaFacts.Target destination = call.targets().getFirst();
        assertEquals(target.fileId(), destination.file());
        assertEquals("read", result.javaFacts().get(destination.file())
                .declarations().get(destination.declaration()).name());
    }

    private static WorkerProtocol.Delivery analyze(Path directory, Module module) throws Exception {
        return analyze(directory, module, TaskBudget.defaults());
    }

    private static WorkerProtocol.Delivery analyze(Path directory, Module module, TaskBudget budget) throws Exception {
        AtomicReference<WorkerProtocol.Delivery> staged = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> start(directory), (fromWorker, toWorker) ->
                    staged.set(WorkerProtocol.analyze(module, fromWorker, toWorker, () -> {},
                            budget, bytes -> true)), () -> {},
                    TimeUnit.SECONDS.toNanos(15), TimeUnit.SECONDS.toNanos(2), 0);
        }
        return staged.get();
    }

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
            WorkerProtocol.Delivery result = analyze(directory, module);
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
        WorkerProtocol.Delivery result = analyze(directory, module);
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
        WorkerProtocol.Delivery result = analyze(directory, module);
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
