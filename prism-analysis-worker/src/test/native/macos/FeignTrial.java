package io.foliumprism.execution.platform.macos;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.State;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.input.SourceText.Range;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.model.enums.RelationKind.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 只投影受限测试宿主实际得到的结果。独立计分器在进程外持有答案
 */
final class FeignTrial {

    private static final List<String> VERBS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE");

    private FeignTrial() {}

    /**
     * 独立于冻结语料计分，在私有副本中补充同路径、不同方法的客户端和控制器
     */
    static void addMethods(Path client, Path controller) throws IOException {
        String web = "org.springframework.web.bind.annotation.";
        StringBuilder requests = new StringBuilder();
        StringBuilder handlers = new StringBuilder();
        for (String verb : VERBS) {
            String annotation = switch (verb) {
                case "HEAD", "OPTIONS", "TRACE" -> "RequestMapping(path=\"/verbs/shared\",method="
                        + web + "RequestMethod." + verb + ")";
                default -> verb.charAt(0) + verb.substring(1).toLowerCase(Locale.ROOT) + "Mapping(\"/verbs/shared\")";
            };
            String declaration = "  @" + web + annotation + " public void by" + verb + "()";
            requests.append(declaration).append(";\r\n");
            handlers.append(declaration).append(" {}\r\n");
        }
        appendMethods(client, requests);
        appendMethods(controller, handlers);
    }

    private static void appendMethods(Path file, StringBuilder methods) throws IOException {
        String original = Files.readString(file);
        int end = original.lastIndexOf('}');
        Files.writeString(file, original.substring(0, end) + methods + original.substring(end));
    }

    static void verifyMethods(SemanticGraph graph) {
        Set<String> verified = new HashSet<>();
        for (SemanticRecord row : graph.records(RecordType.ENTITY)) {
            Entity request = (Entity) row.fact();
            if (request.kind() != EntityKind.FEIGN_REQUEST
                    || !request.segments().equals(List.of("products", "verbs", "shared"))) {
                continue;
            }
            String verb = single(request.methods().values());
            Relation match = single(graph.outgoing(row.id(), HTTP_MATCH));
            String method = single(graph.outgoing(match.toId(), HANDLED_BY)).toId();
            if (match.state() != State.RESOLVED || !((Symbol) graph.get(method).fact()).name().equals("by" + verb)
                    || !verified.add(verb)) {
                throw new AssertionError("同路径的不同 HTTP 方法误匹配");
            }
        }
        if (!verified.equals(Set.copyOf(VERBS))) {
            throw new AssertionError("HTTP 方法覆盖不完整");
        }
        System.out.println("受限同路径八种 HTTP 方法复核通过");
    }

    static void result(String scenario, SemanticGraph graph) {
        List<String> selection = graph.records(RecordType.REPOSITORY).stream()
                .map(row -> ((Repository) row.fact()).repoKey()).sorted().toList();
        List<SemanticRecord> entities = graph.records(RecordType.ENTITY);
        SemanticRecord request = single(entities.stream()
                .filter(row -> ((Entity) row.fact()).kind() == EntityKind.FEIGN_REQUEST).toList());
        Entity mapping = (Entity) request.fact();
        String method = single(graph.incoming(request.id(), DECLARES_REQUEST)).fromId();
        if (!method.equals(mapping.ownerId()) || !((Symbol) graph.get(method).fact()).name().equals("find")
                || entities.stream().filter(row -> ((Entity) row.fact()).kind() == EntityKind.FEIGN_CLIENT).count() != 1) {
            throw new AssertionError("请求声明不符");
        }
        List<List<?>> evidence = new ArrayList<>();
        boolean baseline = scenario.equals("F01");
        int calls = 0;
        for (Relation call : graph.incoming(method, JAVA_CALL)) {
            if (call.state() == State.RESOLVED) {
                String caller = single(graph.incoming(call.fromId(), CONTAINS)).fromId();
                if (!((Symbol) graph.get(caller).fact()).name().equals("load")) {
                    throw new AssertionError("调用者不符");
                }
                calls++;
                if (baseline) {
                    capture(graph, call.fromId(), "call", "C", evidence);
                }
            }
        }
        Decision service = decision(graph, request.id(), TARGET_SERVICE);
        Decision http = decision(graph, request.id(), HTTP_MATCH);
        verifyService(scenario, graph, service);
        List<String> targets = new ArrayList<>();
        Map<String, String> excluded = new HashMap<>();
        for (Option option : http.options()) {
            String endpoint = option.targetId();
            String handler = single(graph.outgoing(endpoint, HANDLED_BY)).toId();
            String label = switch (((Symbol) graph.get(handler).fact()).name()) {
                case "read" -> "A";
                case "detail" -> "B";
                case "update" -> "P";
                case "about" -> "U";
                default -> throw new AssertionError("未知处理方法");
            };
            Entity route = (Entity) graph.get(endpoint).fact();
            String owner = repository(graph, route.serviceId());
            String expected = label.equals("B") && scenario.startsWith("F06") ? "catalog" : "products";
            if (!owner.equals(expected)) {
                throw new AssertionError("端点所属仓不符");
            }
            if (baseline) {
                capture(graph, endpoint, "mvc.annotation", label, evidence);
                if (label.equals("A")) {
                    capture(graph, route.controllerId(), "mvc.annotation", "controller", evidence);
                } else if (label.equals("U")) {
                    capture(graph, route.controllerId(), "mvc.annotation", "bean", evidence);
                }
            }
            if (option.verdict() == Verdict.EXCLUDE) {
                if (!graph.incoming(endpoint, HTTP_MATCH).isEmpty()
                        || excluded.put(label, single(option.reasons())) != null) {
                    throw new AssertionError("排除项可达或重复");
                }
            } else {
                targets.add(label);
            }
        }
        if (baseline) {
            if (!mapping.methods().equals(HttpMethods.of("GET"))
                    || !mapping.segments().equals(List.of("products", "{}"))
                    || service.state() != State.RESOLVED || service.options().size() != 1) {
                throw new AssertionError("请求路径、方法或目标服务不符");
            }
            capture(graph, method, "declaration", "declaration", evidence);
            capture(graph, mapping.clientId(), "feign.annotation", "service", evidence);
            capture(graph, request.id(), "mvc.annotation", "F", evidence);
            String target = single(service.options()).targetId();
            for (Relation configuration : graph.incoming(target, CONFIGURES)) {
                capture(graph, configuration.fromId(), "name", "name", evidence);
            }
        }
        String reason = http.state() == State.RESOLVED ? service.reason() : http.reason();
        emit(Map.of("id", scenario, "selection", selection, "state", http.state().name(),
                "targets", targets.stream().sorted().toList(), "excluded", excluded, "reason", reason,
                "calls", calls, "evidence", evidence));
    }

    /**
     * 按所属事实限定基准区间，其他声明即使恰好引用了相同坐标也不能替代
     */
    private static void capture(SemanticGraph graph, String owner, String role, String label, List<List<?>> evidence) {
        for (String id : graph.get(owner).basis().evidence()) {
            SourceEvidence source = (SourceEvidence) graph.get(id).fact();
            if (role.equals(source.role()) && source.fileId() != null) {
                SourceFile file = (SourceFile) graph.get(source.fileId()).fact();
                Repository repo = (Repository) graph.get(file.repositoryId()).fact();
                Range range = source.range();
                evidence.add(List.of(label, repo.repoKey(), file.path(), range.startLine(),
                        range.startUtf16(), range.endUtf16()));
            }
        }
    }

    private static String repository(SemanticGraph graph, String service) {
        Service owner = (Service) graph.get(service).fact();
        return ((Repository) graph.get(owner.repositoryId()).fact()).repoKey();
    }

    private static void verifyService(String scenario, SemanticGraph graph, Decision service) {
        List<String> expected = switch (scenario) {
            case "F03", "F04", "F04-default", "F08", "F08-unknown", "F12", "F16-conflict", "F16-overlay" -> List.of();
            case "F06" -> List.of("catalog", "products");
            default -> List.of("products");
        };
        State state = switch (expected.size()) {
            case 0 -> State.UNRESOLVED;
            case 1 -> State.RESOLVED;
            default -> State.CANDIDATE;
        };
        List<String> actual = service.options().stream().filter(item -> item.verdict() != Verdict.EXCLUDE)
                .map(item -> repository(graph, item.targetId())).sorted().toList();
        if (service.state() != state || !actual.equals(expected)) {
            throw new AssertionError("服务判定或所属仓不符");
        }
    }

    private static Decision decision(SemanticGraph graph, String request, RelationKind kind) {
        Decision decision = single(graph.decisions(request, kind));
        List<Relation> edges = graph.outgoing(request, kind);
        if (decision.options().stream().filter(option -> option.verdict() != Verdict.EXCLUDE).count() != edges.size()) {
            throw new AssertionError("判定与关系数量不符");
        }
        for (Relation edge : edges) {
            if (!single(graph.incoming(edge.toId(), kind)).equals(edge) || edge.state() != decision.state()
                    || graph.sources(edge.decisionId()).isEmpty()) {
                throw new AssertionError("双向关系、状态或依据不符");
            }
        }
        return decision;
    }

    static void sameGraph(SemanticGraph baseline, SemanticGraph replay) {
        for (RecordType type : RecordType.values()) {
            if (baseline.count(type) != replay.count(type)) {
                throw new AssertionError("倒序记录数变化");
            }
            for (SemanticRecord row : baseline.records(type)) {
                if (!row.revision().equals(replay.get(row.id()).revision())) {
                    throw new AssertionError("倒序修订变化");
                }
            }
        }
    }

    static void emit(Map<String, ?> observed) {
        System.out.println("E01 " + new String(CanonicalJson.bytes(observed), UTF_8));
    }

    private static <T> T single(List<T> values) {
        if (values.size() != 1) {
            throw new AssertionError("应恰有一项");
        }
        return values.getFirst();
    }
}
