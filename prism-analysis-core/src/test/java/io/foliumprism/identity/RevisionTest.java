package io.foliumprism.identity;

import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.identity.StableIds.Revision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RevisionTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final Map<String, ?> EMPTY_BASIS = Map.of(
            "source_evidence_ids", List.of(), "dependencies", List.of(), "rules", List.of());

    @Test
    void hashesTheExactAnalysisProfileIncludingVersionsAndSemanticOptions() {
        Map<String, Object> profile = new HashMap<>();
        profile.put("engine", "0.1");
        profile.put("parser", List.of("jdt", "3.46.0"));
        profile.put("language", List.of("java", "21", false));
        profile.put("platform", List.of("jdk", "21", "a".repeat(64)));
        profile.put("options", Map.of("encoding", "UTF-8", "resolution_policy", "E01_DIRECT_V1",
                "projection_policy", "PUBLIC_FIELDS_V1"));
        List<List<String>> rules = List.of(List.of("a", "1"), List.of("b", "2"));
        profile.put("rules", rules.reversed());

        String original = StableIds.profile(profile);
        assertEquals("bf88e3bc2bcf182d13025ce20b52bf044d953455c9dde7dd8794594b022ceeb6", original);
        profile.put("rules", rules);
        assertEquals(original, StableIds.profile(profile));
        profile.put("rules", List.of(List.of("a", "2"), List.of("b", "2")));
        assertNotEquals(original, StableIds.profile(profile));
        profile.put("rules", rules);
        profile.put("platform", List.of("jdk", "21", "b".repeat(64)));
        assertNotEquals(original, StableIds.profile(profile));
        profile.put("options", Map.of("encoding", "UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> StableIds.profile(profile));
        profile.put("options", Map.of("encoding", "UTF-8", "resolution_policy", "E01_DIRECT_V1",
                "projection_policy", "PUBLIC_FIELDS_V1", "output", "/tmp"));
        assertThrows(IllegalArgumentException.class, () -> StableIds.profile(profile));
    }

    @Test
    void reproducesAllDimensionsOfThePublishedWorkspaceVector() {
        String id = StableIds.logical(WORKSPACE, "WORKSPACE", List.of());
        assertEquals("workspace_4be195cccd0ba8cd1cb69d240d1031972bcb9a1a2446cf3c86f856a0fbe87a1b", id);
        Revision original = StableIds.revision("WORKSPACE", id, Map.of("name", "demo"), Map.of(), EMPTY_BASIS);
        assertEquals("f06cd6281c1f50659dfa154cd809fd0a3f63c0463c3f7f2ca06c95b919391cea", original.semanticHash());
        assertEquals("9cd1990740fd422533139030f8cabba71bd5955bf4bea467c4dd0fd5e23cc11e", original.locationHash());
        assertEquals("3083f9f3eef90d0f3fafe9905aad02006d9317c2fc3feec2e65cafba12c3ad10", original.basisHash());
        assertEquals("fdc16414b1808207400802393f3821d425c8d48e816db3839d6f51a4717ea304", original.revisionId());

        Revision renamed = StableIds.revision("WORKSPACE", id, Map.of("name", "shop"), Map.of(), EMPTY_BASIS);
        assertNotEquals(original.semanticHash(), renamed.semanticHash());
        assertEquals(original.locationHash(), renamed.locationHash());
        assertEquals(original.basisHash(), renamed.basisHash());
        assertNotEquals(original.revisionId(), renamed.revisionId());
    }

    @Test
    void f14MovesOnlyTheEvidenceLocationAndPreservesBothCallSitesAcrossRoots(@TempDir Path root) throws IOException {
        Calls original = calls(root.resolve("base"), "F01", 120, 5);
        Calls moved = calls(root.resolve("edited"), "F14", 122, 6);
        Calls rebound = calls(root.resolve("rebound"), "F14", 122, 6);

        assertEquals(original.symbol(), moved.symbol());
        assertEquals(original.first(), moved.first());
        assertEquals(original.second(), moved.second());
        assertNotEquals(original.first(), original.second());
        assertEquals(original.evidence().semanticHash(), moved.evidence().semanticHash());
        assertEquals(original.evidence().basisHash(), moved.evidence().basisHash());
        assertNotEquals(original.evidence().locationHash(), moved.evidence().locationHash());
        assertNotEquals(original.evidence().revisionId(), moved.evidence().revisionId());
        assertEquals(moved, rebound);
    }

    /**
     * 语料中的两个调用点使用人工给定的声明和结构路径，仅读取原文核对位置
     */
    private Calls calls(Path root, String sample, int start, int line) throws IOException {
        E01Corpus.prepare(Files.createDirectory(root), sample);
        String path = "src/main/java/sample/order/OrderLookup.java";
        byte[] bytes = Files.readAllBytes(root.resolve("fixture/Order Service").resolve(path));
        String text = new String(bytes, UTF_8);
        assertEquals(start, text.indexOf("client.find(id)"));
        assertEquals(start + 17, text.lastIndexOf("client.find(id)"));
        assertEquals(line, text.substring(0, start).lines().count());
        String repository = StableIds.repository(WORKSPACE, "orders");
        String module = StableIds.module(WORKSPACE, repository, "app", "main");
        String symbol = StableIds.logical(WORKSPACE, "SYMBOL", List.of(module, "JAVA", "METHOD",
                "sample.order.OrderLookup", "load", List.of("sample.order.ProductClient", "long")));
        String first = occurrence(symbol, 0);
        String second = occurrence(symbol, 1);
        String id = StableIds.logical(WORKSPACE, "SOURCE_EVIDENCE", List.of(first, "CALL", 0));
        Map<String, ?> data = Map.of("owner_id", first, "role", "CALL", "ordinal", 0, "origin", "SOURCE");
        Map<String, ?> location = Map.of("file_id", StableIds.file(WORKSPACE, repository, path),
                "fingerprint", CanonicalJson.raw(ByteBuffer.wrap(bytes)), "start_utf16", start,
                "end_utf16", start + 15, "start_line", line, "end_line", line);
        return new Calls(symbol, first, second, StableIds.revision("SOURCE_EVIDENCE", id, data, location, EMPTY_BASIS));
    }

    private static String occurrence(String symbol, int index) {
        return StableIds.logical(WORKSPACE, "OCCURRENCE",
                List.of(symbol, "DIRECT_CALL", List.of(List.of("STATEMENT", index), List.of("EXPRESSION", 0)), 0));
    }

    private record Calls(String symbol, String first, String second, Revision evidence) {}

    @Test
    void f15ReversesCandidateAndBasisEnumerationAndSeparatesRuleChanges() {
        List<String> targets = List.of("entity_" + "1".repeat(64), "entity_" + "2".repeat(64));
        List<String> evidence = List.of("source_evidence_" + "3".repeat(64), "source_evidence_" + "4".repeat(64));
        List<List<String>> rules = List.of(List.of("match", "1"), List.of("select", "1"));
        Revision initial = decision(targets, evidence, rules);
        for (int run = 0; run < 3; run++) {
            assertEquals(initial, decision(targets.reversed(), evidence.reversed(), rules.reversed()));
        }
        Revision changed = decision(targets, evidence, List.of(List.of("match", "2"), List.of("select", "1")));
        assertEquals(initial.semanticHash(), changed.semanticHash());
        assertEquals(initial.locationHash(), changed.locationHash());
        assertNotEquals(initial.basisHash(), changed.basisHash());
        assertNotEquals(initial.revisionId(), changed.revisionId());
    }

    /**
     * 人工判定按目标标识组装候选，规则和依赖保留传入顺序交给修订计算
     */
    private Revision decision(List<String> targets, List<String> evidence, List<List<String>> rules) {
        String request = "entity_" + "5".repeat(64);
        List<String> context = List.of("DIRECT");
        String id = StableIds.logical(WORKSPACE, "DECISION", List.of(request, "HTTP_MATCH", context));
        List<?> options = CanonicalJson.sortedUnique(targets).stream().map(target -> Map.of(
                "target_id", target, "verdict", "POSSIBLE", "reasons", List.of("UNKNOWN"),
                "source_evidence_ids", List.of())).toList();
        Map<String, ?> data = Map.of("subject_id", request, "predicate", "HTTP_MATCH", "context_key", context,
                "cardinality", "SINGLE", "state", "CANDIDATE", "reason", "UNKNOWN", "complete", true,
                "options", options);
        List<?> dependencies = evidence.stream().map(source -> List.of(source, "LOCATION", "a".repeat(64))).toList();
        return StableIds.revision("DECISION", id, data, Map.of(),
                Map.of("source_evidence_ids", evidence, "dependencies", dependencies, "rules", rules));
    }

    @Test
    void rejectsMissingEvidenceLocationsInvalidDimensionsAndDuplicateOrSelfDependencies() {
        String id = "decision_" + "1".repeat(64);
        String source = "source_evidence_" + "2".repeat(64);
        String hash = "3".repeat(64);
        List<String> location = List.of(source, "LOCATION", hash);
        for (List<?> dependencies : List.of(List.of(), List.of(List.of(source, "SEMANTIC", hash)),
                List.of(List.of(source, "UNKNOWN", hash)), List.of(location, location),
                List.of(location, List.of(source, "LOCATION", "4".repeat(64))),
                List.of(location, List.of(id, "BASIS", hash)))) {
            Map<String, ?> basis = Map.of("source_evidence_ids", List.of(source), "dependencies", dependencies,
                    "rules", List.of());
            assertThrows(IllegalArgumentException.class,
                    () -> StableIds.revision("DECISION", id, Map.of(), Map.of(), basis));
        }
        assertThrows(IllegalArgumentException.class,
                () -> StableIds.revision("DECISION", id, Map.of("x", 1), Map.of("x", 1), EMPTY_BASIS));
    }

    @Test
    void changingOnlyAnEffectiveConfigurationRevisesTheDecisionUsingIt() {
        String config = StableIds.logical(WORKSPACE, "CONFIG",
                List.of("service_" + "1".repeat(64), "spring.application.name", List.of("BINDING", "orders"), 0));
        String decision = StableIds.logical(WORKSPACE, "DECISION",
                List.of("occurrence_" + "2".repeat(64), "SERVICE", "local"));
        Revision initial = bindingDecision(config, decision, "orders");
        Revision changed = bindingDecision(config, decision, "checkout");
        assertEquals(initial.locationHash(), changed.locationHash());
        assertEquals(initial.semanticHash(), changed.semanticHash());
        assertNotEquals(initial.basisHash(), changed.basisHash());
        assertNotEquals(initial.revisionId(), changed.revisionId());
    }

    private Revision bindingDecision(String config, String decision, String value) {
        Revision binding = StableIds.revision("CONFIG", config, Map.of("state", "KNOWN", "public_value", value),
                Map.of(), EMPTY_BASIS);
        Map<String, ?> basis = Map.of("source_evidence_ids", List.of(), "rules", List.of(),
                "dependencies", List.of(List.of(config, "SEMANTIC", binding.semanticHash())));
        return StableIds.revision("DECISION", decision, Map.of("state", "UNRESOLVED"), Map.of(), basis);
    }
}
