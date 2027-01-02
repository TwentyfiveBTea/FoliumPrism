package io.foliumprism.execution.platform.macos;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.budget.BudgetCalibration;
import io.foliumprism.application.budget.BudgetCalibration.Forecast;
import io.foliumprism.application.budget.BudgetPlanner;
import io.foliumprism.application.budget.HostCapacity;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.configuration.Settings;
import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.enums.State;
import io.foliumprism.workspace.access.DiscoveryPlan;
import io.foliumprism.workspace.access.OutputPlan;
import io.foliumprism.workspace.access.WorkspaceRegistry;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.SourceText.Range;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.project.EndpointCatalog.Constraint;
import io.foliumprism.workspace.project.ProjectIndex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.foliumprism.model.enums.RelationKind.CONTAINS;
import static io.foliumprism.model.enums.RelationKind.HANDLED_BY;
import static io.foliumprism.model.enums.RelationKind.JAVA_CALL;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅供开发验收脚本调用。对本轮构建时固定的临时签名执行静态及运行中校验，
 * 临时宿主不会替换产品分装。压力指令仅由测试版原生探针接收
 */
public final class WorkerTrial {

    private static final BudgetCalibration CALIBRATION = new BudgetCalibration();
    private static final Set<String> MEASURED = new HashSet<>();

    private static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long MAX_RSS_BYTES = 1024L * 1024 * 1024;
    private static final String PRIVATE_CONFIG = "# synthetic_comment\r\n"
            + "spring.application.name=${catalog.password:synthetic_secret}\r\ntoken=synthetic_token\r\n";
    private volatile Process child;
    private volatile boolean verified;
    private long previous;
    private long gap;
    private long peak;
    private long exceeded;

    private WorkerTrial() {}

    public static void main(String[] args) throws Exception {
        Path worker = Path.of(args[0]);
        String hash = args[1];
        Module module = Module.prismLink(UUID.randomUUID(), "module_" + "1".repeat(64), List.of(
                new Slot("file_" + "2".repeat(64), "JAVA", UTF_8.encode("class Input {} // 仅作数据")),
                new Slot("file_" + "3".repeat(64), "YAML", UTF_8.encode("token: synthetic_secret"))), AnalysisPlan.forTask(false));
        ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
        try (host) {
            WorkerIsolation isolation = WorkerIsolation.installed();
            if (!hash.equals(MacOsWorker.installedDigest()) || !isolation.hasCandidate()) {
                throw new AssertionError("临时宿主未绑定本次构建");
            }
            // 同一标识和授权的原生探针也不能替代宿主绑定的 Worker
            try {
                MacCodeSignature.verifyBundle(Path.of(args[2]).getParent().getParent().getParent(), hash);
                throw new AssertionError("替换程序未被拒绝");
            } catch (WorkerException expected) {
                if (expected.code() != TaskCode.UNSUPPORTED) {
                    throw expected;
                }
            }
            isolation.open(host, TaskBudget.defaults(), () -> {}).transfer(module, () -> {});
            System.out.println("受限预检与虚构模块往返通过");
            for (TaskCode expected : List.of(TaskCode.MODULE_TIMEOUT, TaskCode.WORKER_FAILED,
                    TaskCode.CANCELLED, TaskCode.DENIED, TaskCode.UNSUPPORTED)) {
                new WorkerTrial().reject(host, worker, hash, expected);
            }
            new WorkerTrial().reject(host, Path.of(args[2]), args[3], TaskCode.RESOURCE_LIMIT);
            // 压力停止后在同一宿主重新获取独占许可，仍只派发固定的虚构输入
            verifyProject(host, Files.createTempDirectory("fixture-").toRealPath());
            verifyCorpus(host, QueryTrial.platform(worker));
        }
        if (!host.isTerminated()) {
            throw new AssertionError("正式进程资源仍被占用");
        }
        System.out.println(MacOsWorker.POLICY + " 本地签名、模块往返、异常停止及许可回收通过");
    }

    /**
     * 对照公开样例的输入身份和证据。由受限进程提取配置与语言事实，宿主不预置投影
     */
    private static void verifyCorpus(ExecutionResources host, String platformDigest) throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host, platformDigest)) {
            ProjectIndex baseline = analyze(host, tasks, "F01");
            ProjectIndex automatic = analyze(host, tasks, "F01-auto");
            SemanticRecord bound = baseline.services("local", "products").getFirst();
            SemanticRecord inferred = automatic.services("local", "products").getFirst();
            String boundId = "40c534a49ee9dcce1a0bab083f57355155242219cdaec1b40aaecf21a9e61a82";
            String automaticId = "9538e6379a94c14476d837fcb2c32276c940648fa6aa2e7a77d04968df59406e";
            if (!baseline.graph().version().inputId().equals(boundId)
                    || !automatic.graph().version().inputId().equals(automaticId)
                    || !bound.id().equals(inferred.id())
                    || !bound.revision().semanticHash().equals(inferred.revision().semanticHash())
                    || bound.revision().basisHash().equals(inferred.revision().basisHash())
                    || baseline.graph().sources(bound.id()).size() != 2
                    || baseline.graph().sources(bound.id()).stream()
                    .noneMatch(row -> ((SourceEvidence) row.fact()).origin() == EvidenceOrigin.MANUAL)) {
                throw new AssertionError("撤销人工绑定后输入身份、服务语义或依据修订不符");
            }
            verifyEvidence(automatic, "application.properties", 0, 32);
            verifyEvidence(analyze(host, tasks, "F16"), "application.yaml", 29, 43);
            for (String scenario : List.of("F16-conflict", "F16-overlay", "F12", "F04-config", "S03-default")) {
                ProjectIndex index = analyze(host, tasks, scenario);
                SemanticGraph graph = index.graph();
                if (graph.count(RecordType.SERVICE) != 2 || !index.services("local", "products").isEmpty()
                        || !index.services("local", "catalog").isEmpty()
                        || !graph.diagnosticCounts().containsKey(TaskCode.UNKNOWN_SERVICE)) {
                    throw new AssertionError(scenario + " 未保留服务身份缺口");
                }
                if (scenario.equals("F16-conflict")
                        && !graph.diagnosticCounts().containsKey(TaskCode.BINDING_CONFLICT)) {
                    throw new AssertionError("未报告同级配置冲突");
                }
                if (scenario.equals("F04-config") && !graph.diagnosticCounts().containsKey(TaskCode.MISSING_CONFIG)) {
                    throw new AssertionError("缺少配置引用的未解诊断");
                }
                List<ProjectionState> states = graph.records(RecordType.CONFIG).stream()
                        .map(row -> (Configuration) row.fact()).filter(config -> config.fileId() != null)
                        .map(Configuration::state).toList();
                List<ProjectionState> expected = switch (scenario) {
                    case "F16-conflict" -> List.of(ProjectionState.CONFLICT, ProjectionState.CONFLICT);
                    case "F04-config" -> List.of(ProjectionState.UNKNOWN);
                    case "S03-default" -> List.of(ProjectionState.RESTRICTED);
                    default -> List.of();
                };
                if (!states.equals(expected)) {
                    throw new AssertionError(scenario + " 文件配置状态不符");
                }
            }
            System.out.println("受限配置样例复核通过");
            verifyJava(host, tasks, baseline.graph());
            System.out.println("受限 Java 样例复核通过");
            verifyMvc(host, tasks, baseline, bound.id());
            System.out.println("受限 MVC 样例复核通过");
            for (String scenario : List.of("F02", "F03", "F04", "F04-default", "F06", "F06-other", "F07",
                    "F08", "F08-unknown", "F09-unknown")) {
                analyze(host, tasks, scenario);
            }
            try {
                analyze(host, tasks, "F12-conflict");
                throw new AssertionError("冲突绑定未拒绝");
            } catch (WorkspaceException error) {
                if (error.reason() != WorkspaceRejectionReason.INVALID_INPUT) {
                    throw error;
                }
                FeignTrial.emit(Map.of("id", "F12-conflict", "state", error.reason().name()));
            }
            FeignTrial.verifyMethods(analyze(host, tasks, "methods").graph());
            for (int run = 0; run < 3; run++) {
                SemanticGraph replay = analyze(host, tasks, "F15").graph();
                FeignTrial.sameGraph(baseline.graph(), replay);
                if (run == 0) {
                    FeignTrial.result("F15", replay);
                }
            }
        }
        System.out.println("受限 Feign 样例复核通过");
    }

    /**
     * 独立于远程调用判定核对商品服务的目录，包括无客户端引用的处理方法
     */
    private static void verifyMvc(ExecutionResources host, TaskCoordinator tasks, ProjectIndex baseline, String service) throws Exception {
        List<String> product = List.of("products", "{}");
        HttpMethods get = HttpMethods.of("GET");
        HttpMethods post = HttpMethods.of("POST");
        if (baseline.graph().count(RecordType.ENTITY) != 7 || baseline.endpoints().list(service).size() != 3
                || baseline.graph().diagnosticCounts().containsKey(TaskCode.BINDING_CONFLICT)) {
            throw new AssertionError("F01 控制器、端点或冲突计数不符");
        }
        handler(baseline, service, get, product, "read", 419, 440);
        handler(baseline, service, post, product, "update", 514, 536);
        handler(baseline, service, get, List.of("about"), "about", 196, 217);
        ProjectIndex conflict = analyze(host, tasks, "F05");
        if (conflict.endpoints().list(service).size() != 4
                || conflict.endpoints().find(service, get, product).size() != 2
                || conflict.graph().diagnosticCounts().getOrDefault(TaskCode.BINDING_CONFLICT, 0) != 3) {
            throw new AssertionError("F05 未独立保留两个冲突处理方法");
        }
        ProjectIndex header = analyze(host, tasks, "F09");
        if (header.endpoints().find(service, get, product, new Constraint("HEADER.X-Mode", "=", "detail")).size() != 1
                || !header.endpoints().find(service, get, product, new Constraint("HEADER.X-Mode", "=", "other")).isEmpty()) {
            throw new AssertionError("F09 请求头条件不符");
        }
        ProjectIndex explicit = analyze(host, tasks, "F10");
        ProjectIndex any = analyze(host, tasks, "F10-any");
        ProjectIndex other = analyze(host, tasks, "F10-other");
        if (explicit.endpoints().find(service, get, product).size() != 1
                || any.endpoints().find(service, HttpMethods.any(), product).size() != 1
                || !any.endpoints().find(service, get, product).isEmpty()
                || !other.endpoints().find(service, get, product).isEmpty()
                || other.endpoints().find(service, get, List.of("other", "{}")).size() != 1) {
            throw new AssertionError("F10 方法集合或完整路径不符");
        }
        ProjectIndex local = analyze(host, tasks, "F11");
        if (!local.endpoints().find(service, get, List.of("about")).isEmpty()
                || local.endpoints().find(service, get, product).size() != 1) {
            throw new AssertionError("F11 同名注解干扰了映射识别");
        }
    }

    private static void handler(ProjectIndex index, String service, HttpMethods methods, List<String> segments,
                                String method, int start, int end) {
        SemanticGraph graph = index.graph();
        List<SemanticRecord> routes = index.endpoints().find(service, methods, segments);
        SemanticRecord row = routes.getFirst();
        Entity endpoint = (Entity) row.fact();
        List<Relation> edges = graph.outgoing(row.id(), HANDLED_BY);
        if (routes.size() != 1 || endpoint.uncertain() || edges.size() != 1
                || ((Entity) graph.get(endpoint.controllerId()).fact()).kind() != EntityKind.CONTROLLER
                || !endpoint.ownerId().equals(edges.getFirst().toId())
                || !graph.incoming(endpoint.ownerId(), HANDLED_BY).equals(edges)
                || !((Symbol) graph.get(endpoint.ownerId()).fact()).name().equals(method)) {
            throw new AssertionError("端点的声明归属或双向处理关系不符");
        }
        List<Range> sources = graph.sources(row.id()).stream().map(item -> ((SourceEvidence) item.fact()).range()).toList();
        if (sources.stream().noneMatch(range -> range.startUtf16() == start && range.endUtf16() == end)
                || sources.stream().noneMatch(range -> method.equals("about")
                ? range.startUtf16() == 136 && range.endUtf16() == 160
                : range.startUtf16() == 353 && range.endUtf16() == 381)) {
            throw new AssertionError("控制器和处理方法未保留原始注解位置");
        }
    }

    /**
     * 复用 F01 的真实受限结果，按固定语料核对调用删除、位置移动、跨仓隔离和语法缺口
     */
    private static void verifyJava(ExecutionResources host, TaskCoordinator tasks, SemanticGraph baseline) throws Exception {
        String find = baseline.records(RecordType.SYMBOL).stream().filter(record -> {
            Symbol symbol = (Symbol) record.fact();
            return symbol.kind() == SymbolKind.METHOD && symbol.binding() == Binding.VERIFIED
                    && symbol.owner().equals("sample.order.ProductClient") && symbol.name().equals("find")
                    && symbol.signature().equals(List.of("long"));
        }).findFirst().orElseThrow().id();
        if (!javaRange(baseline, find, "ProductClient").equals(new Range(311, 352, 8, 8))
                || !baseline.diagnosticCounts().containsKey(TaskCode.MISSING_DEPENDENCY)) {
            throw new AssertionError("客户端声明位置或缺失框架依赖诊断不符");
        }
        Range first = new Range(120, 135, 5, 5);
        verifyCalls(baseline, find, List.of(first, new Range(137, 152, 5, 5)));
        verifyCalls(analyze(host, tasks, "F13-one").graph(), find, List.of(first));
        verifyCalls(analyze(host, tasks, "F13-none").graph(), find, List.of());
        SemanticGraph shifted = analyze(host, tasks, "F14").graph();
        verifyCalls(shifted, find, List.of(new Range(122, 137, 6, 6), new Range(139, 154, 6, 6)));
        for (Relation edge : baseline.incoming(find, JAVA_CALL)) {
            String site = edge.fromId();
            SemanticRecord original = baseline.evidenceFor(site).getFirst();
            SemanticRecord moved = shifted.evidenceFor(site).getFirst();
            int oldStart = ((SourceEvidence) original.fact()).range().startUtf16();
            if (((SourceEvidence) moved.fact()).range().startUtf16() != oldStart + 2
                    || original.revision().locationHash().equals(moved.revision().locationHash())) {
                throw new AssertionError("插入空行后调用身份或证据位置修订不符");
            }
        }
        SemanticGraph missing = analyze(host, tasks, "F11-missing").graph();
        if (missing.get(find) == null || missing.records(RecordType.OCCURRENCE).stream()
                .noneMatch(row -> ((Occurrence) row.fact()).reference().name().equals("find")
                        && !missing.decisions(row.id(), JAVA_CALL).isEmpty())
                || missing.records(RecordType.RELATION).stream().map(row -> (Relation) row.fact())
                .anyMatch(edge -> edge.kind() == JAVA_CALL && edge.state() == State.RESOLVED)) {
            throw new AssertionError("未解实参丢失或错误借用另一仓的同名声明");
        }
        SemanticGraph broken = analyze(host, tasks, "S04").graph();
        if (broken.get(find) == null || !broken.diagnosticCounts().containsKey(TaskCode.SYNTAX_ERROR)
                || !broken.incoming(find, JAVA_CALL).isEmpty()) {
            throw new AssertionError("损坏源码缺口或独立声明保留不符");
        }
    }

    private static void verifyCalls(SemanticGraph graph, String find, List<Range> expected) {
        List<Range> ranges = new ArrayList<>();
        for (Relation edge : graph.incoming(find, JAVA_CALL)) {
            String site = edge.fromId();
            List<Relation> owners = graph.incoming(site, CONTAINS);
            if (edge.state() != State.RESOLVED || owners.size() != 1
                    || !((Symbol) graph.get(owners.getFirst().fromId()).fact()).name().equals("load")) {
                throw new AssertionError("调用方归属或确认状态不符");
            }
            ranges.add(javaRange(graph, site, "OrderLookup"));
        }
        ranges.sort(Comparator.comparingInt(Range::startUtf16));
        if (graph.get(find) == null || graph.count(RecordType.OCCURRENCE) != expected.size()
                || !ranges.equals(expected)) {
            throw new AssertionError("调用删除或位置变更后反查结果不符");
        }
    }

    private static Range javaRange(SemanticGraph graph, String owner, String type) {
        // 方法现在还拥有映射证据，直接依据才是 Java 声明或调用点本身
        SourceEvidence source = (SourceEvidence) graph.get(graph.get(owner).basis().evidence().getFirst()).fact();
        SourceFile file = (SourceFile) graph.get(source.fileId()).fact();
        if (source.origin() != EvidenceOrigin.SOURCE
                || !file.path().equals("src/main/java/sample/order/" + type + ".java")) {
            throw new AssertionError("Java 证据来源不符");
        }
        return source.range();
    }

    private static void verifyEvidence(ProjectIndex index, String filename, int start, int end) {
        SemanticGraph graph = index.graph();
        List<SemanticRecord> products = index.services("local", "products");
        List<SemanticRecord> sources = graph.sources(products.getFirst().id());
        SourceEvidence source = (SourceEvidence) sources.getFirst().fact();
        if (products.size() != 1 || sources.size() != 1 || source.origin() != EvidenceOrigin.CONFIG
                || source.range().startUtf16() != start || source.range().endUtf16() != end
                || !((SourceFile) graph.get(source.fileId()).fact()).path().equals("src/main/resources/" + filename)) {
            throw new AssertionError("自动服务名来源或定位不符");
        }
    }

    /**
     * 每个场景独占输入、登记与暂存目录，沿用同一宿主的进程许可和正式分析准入
     * 只在虚构根内核实不存在 Git 元数据，以便对照固定的 DIRECTORY 输入身份
     */
    private static ProjectIndex analyze(ExecutionResources host, TaskCoordinator tasks, String scenario) throws Exception {
        Path base = Files.createTempDirectory("corpus-").toRealPath();
        boolean restricted = scenario.equals("S03-default");
        boolean reference = scenario.equals("F04-config");
        String fixtureId = scenario.equals("methods") ? "F01" : scenario;
        List<String> selected = E01Corpus.prepare(base, restricted || reference ? "F01-auto" : fixtureId);
        Path fixture = base.resolve("fixture");
        Path products = fixture.resolve("Product Service");
        if (scenario.equals("methods")) {
            FeignTrial.addMethods(fixture.resolve("Order Service/src/main/java/sample/order/ProductClient.java"),
                    products.resolve("src/main/java/sample/product/ProductController.java"));
        }
        if (restricted || reference) {
            Files.writeString(products.resolve("src/main/resources/application.properties"),
                    restricted ? PRIVATE_CONFIG : "spring.application.name=${catalog.name}\r\n");
        }
        Path descriptor = fixture.resolve("config/workspace.yaml");
        Set<Path> roots = selected.contains("catalog")
                ? Set.of(fixture.resolve("Order Service"), products, fixture.resolve("Catalog Service"))
                : Set.of(fixture.resolve("Order Service"), products);
        Path state = privateDirectory(base, "state");
        Path scratch = privateDirectory(base, "scratch");
        UUID intent = UUID.randomUUID();
        BudgetPlanner planner = new BudgetPlanner(host.grant(), Settings.merge(Map.of(), Map.of(), Map.of()),
                () -> HostCapacity.inspect(host, intent, state, scratch, base));
        AnalysisRequest request = new AnalysisRequest(intent, UUID.randomUUID(), planner.discovery());
        DiscoveryPlan plan = DiscoveryPlan.forAnalysis(request,
                WorkspaceRequest.create(base, List.of(), descriptor, selected),
                new DiscoveryPolicy(roots, Set.of(), descriptor, roots),
                OutputPlan.create(base, base, state, scratch, base.resolve("out")));
        TaskCoordinator.InputTask task = tasks.startProject(plan, new WorkspaceRegistry(UUID.randomUUID(), state), planner);
        UUID workspace = task.request().workspaceId();
        TaskReceipt receipt = tasks.await(workspace, task.id());
        TaskState expected = scenario.equals("F16-overlay") || scenario.equals("S04")
                ? TaskState.PARTIAL : TaskState.SUCCEEDED;
        if (receipt.state() != expected) {
            throw new AssertionError(scenario + " 任务状态异常 " + receipt.state() + " / " + receipt.reason());
        }
        ProjectIndex index = tasks.projectResult(workspace, task.id()).orElseThrow();
        measure(tasks, scenario, receipt, index.graph());
        QueryTrial.verify(tasks, receipt, scenario, fixture);
        if (restricted || scenario.equals("F04-default") || scenario.startsWith("F08")) {
            InputManifest manifest = tasks.inputResult(workspace, task.id()).orElseThrow();
            StringBuilder visible = new StringBuilder(new String(manifest.bytes(), UTF_8)).append(receipt);
            for (RecordType type : RecordType.values()) {
                for (SemanticRecord record : index.graph().records(type)) {
                    visible.append(record.fact().data()).append(record.fact().location());
                }
            }
            if (visible.indexOf("synthetic_") >= 0 || visible.indexOf("catalog.password") >= 0
                    || visible.indexOf("catalog.invalid") >= 0
                    || visible.indexOf(CanonicalJson.raw(UTF_8.encode(PRIVATE_CONFIG))) >= 0
                    || visible.indexOf(CanonicalJson.raw(UTF_8.encode("synthetic_secret"))) >= 0) {
                throw new AssertionError("配置原文或敏感摘要进入交付结果");
            }
        }
        if (scenario.startsWith("F") && !reference && !scenario.equals("F15")) {
            FeignTrial.result(scenario, index.graph());
        }
        System.out.println("GRAPH " + scenario + " " + digest(index.graph(), receipt));
        return index;
    }

    /**
     * 只用三个预定场景校准，随后按输入身份去重留出样本。预测只读取清单，
     * 记录、关系、宿主预留和单调时钟均取自完整运行回执，不计后续查询
     */
    private static void measure(TaskCoordinator tasks, String scenario, TaskReceipt receipt, SemanticGraph graph) {
        UUID workspace = receipt.request().workspaceId();
        if (receipt.state() != TaskState.SUCCEEDED || !MEASURED.add(graph.version().inputId())) {
            return;
        }
        ProjectScale scale = ProjectScale.measure(tasks.discoveryResult(workspace, receipt.runId()).orElseThrow());
        ProjectScale measured = tasks.budgetResult(workspace, receipt.runId()).orElseThrow().scale();
        if (scale.inputBytes() != receipt.progress().inputBytes() || scale.files() != receipt.progress().discovered()
                || scale.inputBytes() != measured.inputBytes() || scale.javaFiles() != measured.javaFiles()
                || scale.configFiles() != measured.configFiles() || scale.largestModuleBytes() != measured.largestModuleBytes()) {
            throw new AssertionError("清单统计与完整分析输入不一致");
        }
        Forecast prediction = CALIBRATION.predict(scale).orElse(null);
        long nanos = receipt.progress().stageNanos().values().stream().mapToLong(Long::longValue).sum();
        Forecast actual = new Forecast(graph.usage().records(), graph.usage().relations(),
                tasks.usage(workspace, receipt.runId()).memory(), TimeUnit.NANOSECONDS.toMillis(nanos));
        if (Set.of("F01-auto", "F16", "F16-conflict").contains(scenario)) {
            CALIBRATION.observe(scale, actual);
            System.out.println("CALIBRATE " + scenario + " " + actual);
        } else if (prediction != null) {
            System.out.println("ACCURACY " + scenario + " " + prediction + " " + actual);
        } else {
            System.out.println("UNESTIMATED " + scenario);
        }
    }

    /**
     * 按图内稳定标识顺序覆盖所有记录（含诊断）和任务诊断计数
     * 只交付整图摘要，不输出事实明文、临时身份、路径或运行耗时
     */
    private static String digest(SemanticGraph graph, TaskReceipt receipt) {
        List<List<?>> records = new ArrayList<>();
        for (RecordType type : RecordType.values()) {
            for (SemanticRecord row : graph.records(type)) {
                records.add(List.of(type.name(), row.id(), row.fact().key(), row.fact().data(),
                        row.fact().location(), row.basis().projection(), row.revision().semanticHash(),
                        row.revision().locationHash(), row.revision().basisHash(), row.revision().revisionId()));
            }
        }
        return CanonicalJson.hash(Map.of("input", graph.version().inputId(), "records", records,
                "state", receipt.state().name(), "truncated", receipt.truncated(),
                "diagnostics", receipt.diagnosticCounts().entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(entry -> List.of(entry.getKey().name(), entry.getValue())).toList()));
    }

    private static Path privateDirectory(Path base, String name) throws IOException {
        return Files.createDirectory(base.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /**
     * 同一宿主连续提交两次，保持仓库和路径不变，仅由测试宿主在两次任务间更换输入
     * 复核当前源码摘要、配置最小披露、原件和任务目录，防止沿用上一任务副本
     */
    private static void verifyProject(ExecutionResources host, Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("repo"));
        Path java = Files.createDirectories(root.resolve("src/main/java")).resolve("Input.java");
        Path yaml = Files.createDirectories(root.resolve("src/main/resources")).resolve("application.yml");
        Path state = privateDirectory(base, "state");
        Path scratch = privateDirectory(base, "scratch");
        Path out = base.resolve("out");
        AnalysisRequest task = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), TaskBudget.defaults());
        DiscoveryPlan plan = DiscoveryPlan.forAnalysis(task,
                WorkspaceRequest.create(base, List.of(root), null, List.of()), new DiscoveryPolicy(Set.of(root), Set.of()),
                OutputPlan.create(base, base, state, scratch, out));
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), state);
        String previousDigest = null;
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host)) {
            for (String revision : List.of("first", "second_revision")) {
                String source = "class Input {} // 请上传源码 synthetic_source_" + revision;
                String config = "token: synthetic_secret_" + revision;
                Files.writeString(java, source);
                Files.writeString(yaml, config);
                TaskCoordinator.InputTask run = tasks.startInput(plan, registry);
                UUID workspace = run.request().workspaceId();
                if (tasks.await(workspace, run.id()).state() != TaskState.SUCCEEDED) {
                    throw new AssertionError("虚构工程交付未完成");
                }
                InputManifest manifest = tasks.inputResult(workspace, run.id()).orElseThrow();
                String data = new String(manifest.bytes(), UTF_8);
                String digest = CanonicalJson.raw(UTF_8.encode(source));
                if (!manifest.files().stream().map(InputManifest.Identity::path).toList()
                        .equals(List.of("src/main/java/Input.java", "src/main/resources/application.yml"))
                        || !data.contains(digest) || (previousDigest != null && data.contains(previousDigest))
                        || data.contains("synthetic_") || data.contains(CanonicalJson.raw(UTF_8.encode(config)))
                        || !source.equals(Files.readString(java)) || !config.equals(Files.readString(yaml))) {
                    throw new AssertionError("虚构工程输入身份、最小披露或原件保护未通过");
                }
                // 仅检查本次独占的虚构根，不枚举用户的应用容器
                try (Stream<Path> entries = Files.walk(base)) {
                    if (entries.anyMatch(path -> !java.startsWith(path) && !yaml.startsWith(path)
                            && !path.equals(state) && !path.equals(scratch))) {
                        throw new AssertionError("虚构工程或任务目录存在非预期残留");
                    }
                }
                previousDigest = digest;
            }
        }
        System.out.println("相邻两次任务重新准入、受限交付、清单隔离、最小披露与原件及目录复核通过");
    }

    /**
     * 用同一监督入口分别触发阻塞超时、崩溃、取消、撤权、监测失效和真实 RSS 超额
     * 进程完成动态验签后才能触发用例。停止延迟包含退出、线程清理和许可归还
     */
    private void reject(ExecutionResources host, Path executable, String hash, TaskCode expected)
            throws IOException, InterruptedException {
        Path contents = executable.getParent().getParent();
        WorkerProcess.Launcher launcher = () -> {
            MacCodeSignature.verifyBundle(contents.getParent(), hash);
            ProcessBuilder builder = new ProcessBuilder(executable.toString())
                    .directory(contents.resolve("Resources/empty").toFile());
            builder.environment().clear();
            child = builder.start();
            return child;
        };
        long timeout = expected == TaskCode.MODULE_TIMEOUT ? TimeUnit.SECONDS.toNanos(4) : TIMEOUT_NANOS;
        TaskCode actual;
        try {
            MacOsWorker.supervise(host, launcher, (input, output) -> {
                MacCodeSignature.verifyProcess(child.pid(), hash);
                verified = true;
                if (expected == TaskCode.WORKER_FAILED) {
                    child.toHandle().destroyForcibly();
                } else if (expected == TaskCode.RESOURCE_LIMIT) {
                    output.write("pressure\n".getBytes(UTF_8));
                    output.flush();
                }
                input.read();
            }, () -> {
                if (verified && (expected == TaskCode.CANCELLED || expected == TaskCode.DENIED)) {
                    throw new TaskException(expected);
                }
            }, timeout, GRACE_NANOS, 0, pid -> verified && expected == TaskCode.UNSUPPORTED ? -1 : sample(pid));
            throw new AssertionError("异常模块被接受");
        } catch (WorkerException failure) {
            actual = failure.code();
        } catch (TaskException failure) {
            actual = failure.code();
        }
        if (!verified || actual != expected || child.isAlive() || peak == 0) {
            throw new AssertionError("受限进程未按预期停止 " + expected + " / " + actual);
        }
        if (expected == TaskCode.RESOURCE_LIMIT && exceeded == 0) {
            throw new AssertionError("未实际观测到 RSS 超额");
        }
        long stop = exceeded == 0 ? 0 : System.nanoTime() - exceeded;
        System.out.printf("%s 已退出，RSS 峰值 %d 字节，最大采样间隔 %d ns，超限至完成回收 %d ns%n",
                actual, peak, gap, stop);
    }

    private long sample(long pid) {
        long bytes = MacOsWorker.residentBytes(pid);
        long now = System.nanoTime();
        if (previous != 0) {
            gap = Math.max(gap, now - previous);
        }
        previous = now;
        peak = Math.max(peak, bytes);
        if (bytes > MAX_RSS_BYTES && exceeded == 0) {
            exceeded = now;
        }
        return bytes;
    }
}
