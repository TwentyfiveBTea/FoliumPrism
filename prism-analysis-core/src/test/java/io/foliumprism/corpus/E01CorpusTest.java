package io.foliumprism.corpus;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static io.foliumprism.corpus.E01Corpus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 只校验公开样例与独立标准答案的原始字节、固定清单和位置，不调用产品分析器。
 */
class E01CorpusTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, String> ROOTS = Map.of("orders", ORDERS, "products", PRODUCTS);

    private record Evidence(String id, String repoKey, String path, int line,
                            int startUtf16, int endUtf16, String text) {}

    @Test
    void matchesFrozenSourceBytes() throws Exception {
        Set<String> found = new TreeSet<>();
        for (JsonNode repo : manifest().get("repositories")) {
            for (JsonNode file : repo.get("files")) {
                String path = ROOTS.get(repo.get("repo_key").asString()) + file.get(0).asString();
                assertTrue(found.add(path), path);
                byte[] bytes = resource("input/" + path);
                if (path.equals(PROPERTIES)) {
                    // 清单中的配置摘要只代表投影，原始测试文件需单独核对。
                    assertEquals(34, bytes.length);
                    assertEquals("adae6d1d0b49b251fb4199d77d178a31de939c479eb2ae2e283989b1ae7bb363", hash(bytes));
                } else {
                    assertEquals(file.get(4).asInt(), bytes.length, path);
                    assertEquals(file.get(3).asString(), hash(bytes), path);
                }
            }
        }
        assertEquals(Set.of(LOOKUP, CLIENT, CONTROLLER, ABOUT, PROPERTIES), found);
    }

    @Test
    void retrievesEachEvidenceRangeFromUnmodifiedUtf16Text() throws IOException {
        Set<String> ids = new TreeSet<>();
        for (Evidence row : ExpectedRecords.read("evidence.jsonl", Evidence.class)) {
            String id = row.id();
            assertTrue(ids.add(id), id);
            assertTrue(ROOTS.containsKey(row.repoKey()), id);
            String path = ROOTS.get(row.repoKey()) + row.path();
            String text = new String(resource("input/" + path), UTF_8);
            int start = row.startUtf16();
            int end = row.endUtf16();
            assertTrue(start >= 0 && start < end && end <= text.length(), id);
            if (id.equals("C1") || id.equals("C2")) {
                assertEquals(id.equals("C1") ? 120 : 137, start);
            }
            assertEquals(row.text(), text.substring(start, end), id);
            assertEquals(row.line(), 1 + text.substring(0, start).chars().filter(c -> c == '\n').count(), id);
        }
        assertEquals(Set.of("C1", "C2", "service", "F", "declaration", "controller", "prefix",
                "A", "P", "bean", "U", "name"), ids);
    }

    @Test
    void distinguishesCallsFromRequestsAndReverseLookups() throws IOException {
        JsonNode answer = JSON.readTree(resource("expected/baseline.json"));
        assertEquals("e01-mini-v1", answer.get("corpus").asString());
        assertEquals(JSON.readTree("""
                {"repositories":2,"modules":2,"services":2,"java":4,"config":1,
                 "clients":1,"requests":1,"calls":2,"controllers":2,"endpoints":3}
                """), answer.get("inventory"));
        assertEquals(JSON.readTree("""
                {"CONTAINS":2,"JAVA_CALL":2,"DECLARES_REQUEST":1,
                 "TARGET_SERVICE":1,"HTTP_MATCH":1,"HANDLED_BY":3}
                """), answer.get("edges"));
        assertEquals(JSON.readTree("{\"C1\":\"F\",\"C2\":\"F\"}"), answer.get("calls"));
        assertEquals(JSON.readTree("""
                {"requests":["F"],"clientMethods":1,"calls":["C1","C2"],"callers":1}
                """), answer.at("/reverse/A"));
        assertEquals(JSON.createArrayNode(), answer.at("/reverse/P/calls"));
        assertEquals(JSON.createArrayNode(), answer.at("/reverse/U/calls"));
        assertEquals("GET", answer.at("/F/method").asString());
        assertEquals("/products/{id}", answer.at("/F/path").asString());
        assertEquals("/products/{sku}", answer.at("/endpoints/A/path").asString());
        assertEquals("POST", answer.at("/endpoints/P/method").asString());
        assertEquals("/about", answer.at("/endpoints/U/path").asString());
    }

    @Test
    void verifiesPublishedIdentityVectorsWithoutRunningTheEngine() throws Exception {
        JsonNode answer = JSON.readTree(resource("expected/baseline.json"));
        byte[] projection = JSON.writeValueAsBytes(answer.get("projection"));
        assertEquals(55, projection.length);
        assertEquals(answer.get("projection_sha256").asString(), hash(projection));
        String scope = hash(JSON.writeValueAsBytes(List.of("scope", 1, answer.get("workspace"), "main", "local",
                List.of(List.of("orders", "app", "main"), List.of("products", "app", "main")),
                Map.of("mode", "EXPLICIT_MAIN"), List.of("e01.direct"))));
        assertEquals(answer.get("scope_id").asString(), scope);

        // 直接使用顺序已固定的向量，不在测试层实现通用清单规范化。
        ObjectNode manifest = manifest();
        assertEquals(1264, JSON.writeValueAsBytes(manifest).length);
        assertEquals(hash(projection), manifest.at("/repositories/1/files/2/3").asString());
        List<?> input = List.of("input", 1, scope, manifest);
        assertEquals(answer.get("input_id").asString(), hash(JSON.writeValueAsBytes(input)));
        ((ArrayNode) manifest.get("bindings")).remove(1);
        assertEquals(answer.get("automatic_input_id").asString(), hash(JSON.writeValueAsBytes(input)));
    }

    private static ObjectNode manifest() throws IOException {
        return (ObjectNode) JSON.readTree(resource("expected/manifest.json"));
    }

    private static String hash(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
