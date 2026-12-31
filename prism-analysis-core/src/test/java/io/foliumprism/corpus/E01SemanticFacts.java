package io.foliumprism.corpus;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.Basis;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.Fact;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.foliumprism.corpus.E01Corpus.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.model.symbol.enums.Binding.VERIFIED;
import static io.foliumprism.model.symbol.enums.SymbolKind.*;
import static io.foliumprism.resolution.enums.Verdict.*;
import static io.foliumprism.workspace.enums.ProjectionState.KNOWN;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 在本题实际字节上定位手工指定的声明和调用，提供候选原料，不读取预期答案或启动解析器
 */
final class E01SemanticFacts {

    private static final List<Integer> SLOT = List.of(0, 0);
    private static final TaskBudget BUDGET = TaskBudget.defaults();
    private static final String FIND_DECLARATION = "String find(@PathVariable(\"id\") long id);";

    final ModelVersion version;
    final SemanticGraph graph;
    final SemanticRecord request;
    final Map<String, SemanticRecord> evidence = new LinkedHashMap<>();
    final Map<String, SemanticRecord> endpoints = new LinkedHashMap<>();

    private final String scenario;
    private final List<SemanticRecord> records = new ArrayList<>();
    private final Map<String, Input> inputs = new HashMap<>();
    private final Map<String, SemanticRecord> services = new HashMap<>();

    private record Input(SourceFile file, EvidenceSource source, String text) {}

    E01SemanticFacts(Path directory, String scenario) throws Exception {
        this.scenario = scenario;
        List<String> selection = E01Corpus.prepare(directory, scenario);
        Path root = directory.resolve("fixture");
        WorkspaceDescription description = WorkspaceRequest.create(root, List.of(), Path.of(CONFIG), selection)
                .resolve(ByteBuffer.wrap(Files.readAllBytes(root.resolve(CONFIG))));
        version = fixedInput(root, description, selection);
        add(new Workspace(description.name()));
        for (String key : selection) {
            SemanticRecord repository = add(new Repository(key, "DIRECTORY", null, null));
            SemanticRecord module = add(new SourceModule(repository.id(), "app", List.of("src/main/java")));
            services.put(key, add(new Service(repository.id(), "app", List.of(module.id()), List.of(key), "local")));
        }
        inputs.values().forEach(input -> add(input.file()));
        request = orders();
        if (selection.contains("products")) {
            products(description.bindings().containsKey("products"));
        } else {
            decide(request, TARGET_SERVICE, "MISSING_SOURCE", List.of(), List.of(evidence.get("service")),
                    List.of(request));
        }
        graph = SemanticGraph.build(version, scenario.equals("F15") ? records.reversed() : records, BUDGET, () -> {});
    }

    /**
     * 复用固定输入算法，F03 只纳入订单仓，其余变体按各自版本重算原文和配置投影指纹
     */
    private ModelVersion fixedInput(Path root, WorkspaceDescription description, List<String> selection)
            throws Exception {
        List<Project> projects = new ArrayList<>();
        Map<File, FileFingerprint> fingerprints = new HashMap<>();
        Map<Project, GitState> states = new HashMap<>();
        for (String key : selection) {
            Project project = new Project(projects.size() + 1, key, "app", "src/main/java");
            projects.add(project);
            states.put(project, GitState.directory());
            String repo = StableIds.repository(description.workspaceId(), key);
            String module = StableIds.module(description.workspaceId(), repo, "app", "main");
            List<String> paths = key.equals("orders") ? List.of(LOOKUP, CLIENT) : List.of(CONTROLLER, ABOUT, PROPERTIES);
            for (String path : paths) {
                String relative = path.substring(path.indexOf('/') + 1);
                String id = StableIds.file(description.workspaceId(), repo, relative);
                ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(root.resolve(path)));
                boolean config = path.equals(PROPERTIES);
                EvidenceSource source = config ? EvidenceSource.configuration(id, bytes, List.of(
                        new FileFingerprint.Field("spring.application.name", 0, KNOWN, "products", 0, 32)))
                        : EvidenceSource.javaSource(id, bytes);
                File file = new File(project, relative, config ? Inclusion.EXPLICIT_CONFIG : Inclusion.JAVA, bytes.remaining());
                fingerprints.put(file, source.fingerprint());
                inputs.put(path, new Input(new SourceFile(repo, module, relative, source.fingerprint()), source,
                        UTF_8.decode(bytes).toString()));
            }
        }
        String scope = StableIds.scope(description.workspaceId(), description.dataset(), description.environment(),
                selection.stream().map(key -> List.of(key, "app", "main")).toList(),
                Map.of("mode", "EXPLICIT_MAIN"), List.of("e01.direct"));
        InputManifest manifest = InputManifest.create(description, scope, projects, fingerprints, states);
        return new ModelVersion(description.workspaceId(), manifest.inputId());
    }

    List<SemanticRecord> inputs() {
        return List.copyOf(records);
    }

    private SemanticRecord add(Fact fact) {
        return add(fact, Basis.empty());
    }

    private SemanticRecord add(Fact fact, Basis basis) {
        SemanticRecord row = version.record(fact, basis);
        records.add(row);
        return row;
    }

    private SemanticRecord symbol(String path, SymbolKind kind, String owner, String name, String... signature) {
        SourceFile file = inputs.get(path).file();
        return add(new Symbol(file.moduleId(), file.id(version.workspace()), kind, owner, name, List.of(signature), VERIFIED));
    }

    private SemanticRecord locate(String label, SemanticRecord owner, String path, String needle)
            throws WorkspaceException {
        Input input = inputs.get(path);
        int start = label.equals("C2") || label.equals("B") ? input.text().lastIndexOf(needle) : input.text().indexOf(needle);
        String role = label.equals("prefix") ? "prefix" : "declaration";
        SemanticRecord source = add(input.source().evidence(owner.id(), role, 0, start, start + needle.length()));
        evidence.put(label, source);
        return source;
    }

    private SemanticRecord decide(SemanticRecord subject, RelationKind predicate, String reason, List<Option> options,
                                  List<SemanticRecord> sources, List<SemanticRecord> dependencies) {
        Decision decision = Decision.resolve(subject.id(), predicate, List.of("direct", SLOT), true, reason,
                scenario.equals("F15") ? options.reversed() : options, BUDGET);
        return add(decision, Basis.derive("e01." + predicate.name(), "1", sources, dependencies));
    }

    private SemanticRecord orders() throws WorkspaceException {
        SemanticRecord type = symbol(CLIENT, TYPE, "sample.order", "ProductClient");
        SemanticRecord client = add(Entity.client(type.id(), SLOT, "products", "/products", List.of()));
        locate("service", client, CLIENT, "@FeignClient(name=\"products\", path=\"/products\")");
        SemanticRecord find = symbol(CLIENT, METHOD, "sample.order.ProductClient", "find", "long");
        SemanticRecord declaration = locate("declaration", find, CLIENT, FIND_DECLARATION);
        boolean unknown = scenario.equals("F09-unknown");
        SemanticRecord remote = add(Entity.request(find.id(), SLOT, client.id(), "products",
                unknown ? HttpMethods.unknown() : HttpMethods.of("GET"), List.of("/products", "/{id}"), List.of()));
        SemanticRecord mapping = locate("F", remote, CLIENT, unknown
                ? "@RequestMapping(value=\"/{id}\", method=Missing.VERB)" : "@GetMapping(\"/{id}\")");
        add(Relation.structure(DECLARES_REQUEST, find.id(), remote.id(), remote.id()), Basis.direct(mapping));

        SemanticRecord load = symbol(LOOKUP, METHOD, "sample.order.OrderLookup", "load", "sample.order.ProductClient", "long");
        for (int index = 0; index < 2; index++) {
            Occurrence.Reference reference = new Occurrence.Reference("sample.order.ProductClient", "find", List.of("long"), null);
            SemanticRecord call = add(new Occurrence(load.id(), inputs.get(LOOKUP).file().id(version.workspace()),
                    List.of(new Occurrence.Step("statement", index)), 0, reference));
            SemanticRecord source = locate("C" + (index + 1), call, LOOKUP, "client.find(id)");
            add(Relation.structure(CONTAINS, load.id(), call.id(), call.id()), Basis.direct(source));
            Option target = new Option(find.id(), ACCEPT, List.of("SIGNATURE"), List.of(declaration.id()));
            decide(call, JAVA_CALL, "SIGNATURE", List.of(target), List.of(source, declaration), List.of(call, find));
        }
        return remote;
    }

    private void products(boolean bound) throws WorkspaceException {
        SemanticRecord service = services.get("products");
        SemanticRecord config = add(new Configuration(service.id(), inputs.get(PROPERTIES).file().id(version.workspace()),
                0, KNOWN, "products", List.of()));
        SemanticRecord name = locate("name", config, PROPERTIES, "spring.application.name=products");
        add(Relation.structure(CONFIGURES, config.id(), service.id(), config.id()), Basis.direct(name));
        List<SemanticRecord> sources = new ArrayList<>(List.of(evidence.get("service"), name));
        if (bound) {
            String revision = CanonicalJson.hash(List.of("products", "products"));
            sources.add(add(SourceEvidence.manual(service.id(), "binding", 0, "products", "products", revision)));
        }
        String reason = bound ? "BINDING" : "APPLICATION_NAME";
        Option target = new Option(service.id(), ACCEPT, List.of(reason), sources.stream().map(SemanticRecord::id).toList());
        SemanticRecord targetDecision = decide(request, TARGET_SERVICE, reason, List.of(target), sources,
                List.of(request, config, service));

        SemanticRecord type = symbol(CONTROLLER, TYPE, "sample.product", "ProductController");
        SemanticRecord controller = add(Entity.controller(type.id(), SLOT, service.id(), "RestController", "/products"));
        locate("controller", controller, CONTROLLER, "@RestController");
        locate("prefix", controller, CONTROLLER, "@RequestMapping(\"/products\")");
        String get = "@GetMapping(\"/{sku}\")";
        String header = "@GetMapping(value=\"/{sku}\", headers=\"X-Mode=detail\")";
        if (!scenario.equals("F07")) {
            productEndpoint("A", controller, "read", scenario.equals("F09") ? header : get);
        }
        if (scenario.equals("F02") || scenario.equals("F05")) {
            productEndpoint("B", controller, "detail", scenario.equals("F02") ? header : get);
        }
        productEndpoint("P", controller, "update", "@PostMapping(\"/{sku}\")");

        SemanticRecord about = symbol(ABOUT, TYPE, "sample.product", "AboutController");
        SemanticRecord bean = add(Entity.controller(about.id(), SLOT, service.id(), "Controller", ""));
        locate("bean", bean, ABOUT, "@Controller(\"aboutBean\")");
        SemanticRecord method = symbol(ABOUT, METHOD, "sample.product.AboutController", "about");
        SemanticRecord mapping = locate("U", method, ABOUT, "@GetMapping(\"/about\")");
        endpoint("U", method, bean, mapping, "GET", List.of("/about"), List.of());
        match(targetDecision);
    }

    private void productEndpoint(String label, SemanticRecord controller, String name, String annotation)
            throws WorkspaceException {
        SemanticRecord method = symbol(CONTROLLER, METHOD, "sample.product.ProductController", name, "long");
        SemanticRecord mapping = locate(label, method, CONTROLLER, annotation);
        List<Condition> conditions = annotation.contains("X-Mode")
                ? List.of(new Condition("HEADER.X-Mode", "=", "detail", true, mapping.id())) : List.of();
        endpoint(label, method, controller, mapping, label.equals("P") ? "POST" : "GET",
                List.of("/products", "/{sku}"), conditions);
    }

    private void endpoint(String label, SemanticRecord method, SemanticRecord controller, SemanticRecord mapping,
                          String verb, List<String> path, List<Condition> conditions) {
        SemanticRecord endpoint = add(Entity.endpoint(method.id(), SLOT, controller.id(), services.get("products").id(),
                HttpMethods.of(verb), path, conditions));
        endpoints.put(label, endpoint);
        add(Relation.structure(HANDLED_BY, endpoint.id(), method.id(), endpoint.id()), Basis.direct(mapping));
    }

    private Option option(String label, Verdict verdict, String reason) {
        return new Option(endpoints.get(label).id(), verdict, List.of(reason), List.of(evidence.get(label).id()));
    }

    /**
     * 直接指定每个端点的原始比较结果，尤其 F02 的 A 单独满足约束，整体判定必须将其降为可能项
     */
    private void match(SemanticRecord targetDecision) {
        List<Option> options = new ArrayList<>();
        boolean unknownMethod = scenario.equals("F09-unknown");
        options.add(unknownMethod ? option("P", POSSIBLE, "UNKNOWN_METHOD") : option("P", EXCLUDE, "METHOD"));
        options.add(option("U", EXCLUDE, "PATH"));
        String reason = switch (scenario) {
            case "F02" -> {
                options.add(option("A", ACCEPT, "MATCH"));
                options.add(option("B", POSSIBLE, "UNKNOWN_HEADER"));
                yield "UNKNOWN_HEADER";
            }
            case "F05" -> {
                options.add(option("A", DISPUTED, "DUPLICATE_MAPPING"));
                options.add(option("B", DISPUTED, "DUPLICATE_MAPPING"));
                yield "DUPLICATE_MAPPING";
            }
            case "F07" -> "NO_ROUTE";
            case "F09", "F09-unknown" -> {
                String unknown = unknownMethod ? "UNKNOWN_METHOD" : "UNKNOWN_HEADER";
                options.add(option("A", POSSIBLE, unknown));
                yield unknown;
            }
            default -> {
                options.add(option("A", ACCEPT, "MATCH"));
                yield "UNIQUE";
            }
        };
        List<SemanticRecord> sources = new ArrayList<>(List.of(evidence.get("F"), evidence.get("prefix"),
                evidence.get("controller"), evidence.get("bean")));
        endpoints.keySet().forEach(label -> sources.add(evidence.get(label)));
        List<SemanticRecord> inputs = new ArrayList<>(List.of(request, targetDecision));
        inputs.addAll(endpoints.values());
        decide(request, HTTP_MATCH, reason, options, sources, inputs);
    }
}
