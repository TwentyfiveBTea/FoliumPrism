package io.foliumprism.corpus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.foliumprism.corpus.E01Corpus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 核对样例输入与预期的一一对应关系。状态描述静态请求判定，调用数单独记录。
 */
class E01VariantsTest {

    private record Answer(String id, List<String> selection, String state, List<String> targets,
                          Map<String, String> excluded, String reason, int calls) {}

    private static List<Answer> answers() throws IOException {
        return ExpectedRecords.read("cases.jsonl", Answer.class);
    }

    @Test
    void freezesTheFirstFourJudgmentsIndependentlyOfAnalysis() throws IOException {
        Map<String, Answer> cases = answers().stream().collect(Collectors.toMap(Answer::id, a -> a));
        Map<String, String> rejected = Map.of("P", "METHOD", "U", "PATH");
        List<String> both = List.of("orders", "products");
        assertEquals(new Answer("F01", both, "RESOLVED", List.of("A"), rejected, "BINDING", 2), cases.get("F01"));
        assertEquals(new Answer("F02", both, "CANDIDATE", List.of("A", "B"), rejected, "UNKNOWN_HEADER", 2),
                cases.get("F02"));
        assertEquals(new Answer("F03", List.of("orders"), "UNRESOLVED", List.of(), Map.of(), "MISSING_SOURCE", 2),
                cases.get("F03"));
        assertEquals(new Answer("F04", both, "UNRESOLVED", List.of(), Map.of(), "MISSING_CONFIG", 2), cases.get("F04"));
        assertEquals(inputs().keySet(), cases.keySet());
        assertEquals(30, cases.size());
    }

    @ParameterizedTest
    @MethodSource("answers")
    void preparesOnlyFrozenFilesInAnIndependentWorkspace(Answer answer, @TempDir Path directory) throws Exception {
        assertEquals(answer.selection(), prepare(directory, answer.id()));
        Path root = directory.resolve("fixture");
        assertEquals(inputs().get(answer.id()), fingerprint(root));
        assertTrue(Collections.disjoint(answer.targets(), answer.excluded().keySet()));
        assertEquals(answer.targets().size(), Set.copyOf(answer.targets()).size());
        switch (answer.state()) {
            case "RESOLVED" -> assertEquals(1, answer.targets().size());
            case "CANDIDATE" -> assertFalse(answer.targets().isEmpty());
            case "CONFLICT" -> assertEquals(Set.of("A", "B"), Set.copyOf(answer.targets()));
            case "UNRESOLVED", "INVALID_INPUT", "PARTIAL_OR_FAILED" -> assertTrue(answer.targets().isEmpty());
            default -> fail("未定义的预期状态");
        }
        assertFalse(answer.reason().isBlank());
        assertTrue(answer.calls() >= 0 && answer.calls() <= 2);
    }

    @Test
    void distinguishesUnknownHeadersFromDuplicateRoutes(@TempDir Path directory) throws IOException {
        String conditional = read(directory, "F02", CONTROLLER);
        String duplicate = read(directory, "F05", CONTROLLER);
        assertEquals("@GetMapping(value=\"/{sku}\", headers=\"X-Mode=detail\")", conditional.substring(514, 566));
        assertEquals("@PostMapping(\"/{sku}\")", conditional.substring(642, 664));
        assertEquals("@GetMapping(\"/{sku}\")", duplicate.substring(514, 535));
        assertTrue(duplicate.contains("String read("));
        assertTrue(duplicate.contains("String detail("));
        assertEquals(duplicate, conditional.replace("value=\"/{sku}\", headers=\"X-Mode=detail\"", "\"/{sku}\""));
    }

    @Test
    void shrinkingScopeKeepsSourceWhileUnknownServiceChangesOnlyTheClient(@TempDir Path directory) throws IOException {
        assertArrayEquals(resource("input/" + CONTROLLER), read(directory, "F03", CONTROLLER).getBytes(UTF_8));
        String client = read(directory, "F04", CLIENT);
        assertEquals("${catalog.name}", client.substring(221, 236));
        assertEquals("@GetMapping(\"/{id}\")", client.substring(294, 314));
        assertEquals(new String(resource("input/" + CLIENT), UTF_8), client.replace("${catalog.name}", "products"));
        assertEquals("spring.application.name=products\r\n",
                Files.readString(directory.resolve("F04/fixture").resolve(PROPERTIES)));
    }

    @Test
    void deletedCallsAndMovedRootsPreservePreviousInputs(@TempDir Path directory) throws IOException {
        String base = read(directory, "F01", LOOKUP);
        assertEquals(base.replace("client.find(id); ", ""), read(directory, "F13-one", LOOKUP));
        assertFalse(read(directory, "F13-none", LOOKUP).contains("client.find("));
        String shifted = read(directory, "F14", LOOKUP);
        assertEquals(base.replace("  public void load", "\r\n  public void load"), shifted);
        assertEquals(122, shifted.indexOf("client.find(id)"));
        assertEquals(139, shifted.lastIndexOf("client.find(id)"));
        Path moved = Files.createDirectory(directory.resolve("moved"));
        assertEquals(shifted, read(moved, "F14", LOOKUP));
        assertEquals(base, Files.readString(directory.resolve("F01/fixture").resolve(LOOKUP)));
    }

    @Test
    void reversedRepositoryOrderAndRepeatedPreparationPreserveSourceBytes(@TempDir Path directory) throws Exception {
        for (int run = 0; run < 3; run++) {
            Path parent = Files.createDirectory(directory.resolve("run-" + run));
            String config = read(parent, "F15", CONFIG);
            assertTrue(config.indexOf("repo_key: products") < config.indexOf("repo_key: orders"));
            Path root = parent.resolve("F15/fixture");
            for (String path : List.of(LOOKUP, CLIENT, CONTROLLER, ABOUT, PROPERTIES)) {
                assertArrayEquals(resource("input/" + path), Files.readAllBytes(root.resolve(path)));
            }
        }
    }

    private static String read(Path directory, String id, String path) throws IOException {
        Path parent = Files.createDirectory(directory.resolve(id));
        prepare(parent, id);
        return Files.readString(parent.resolve("fixture").resolve(path));
    }

    private static Map<String, String> inputs() throws IOException {
        return new JsonMapper().readValue(resource("expected/inputs.json"),
                new TypeReference<>() {});
    }

    /**
     * 仅用于锁定测试目录的相对路径和文件字节，与产品的范围标识及配置投影分开。
     */
    private static String fingerprint(Path root) throws Exception {
        TreeMap<String, Path> files = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile).forEach(path ->
                    files.put(root.relativize(path).toString().replace('\\', '/'), path));
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
        for (Map.Entry<String, Path> file : files.entrySet()) {
            digest.update(file.getKey().getBytes(UTF_8));
            digest.update((byte) 0);
            digest.update(fileDigest.digest(Files.readAllBytes(file.getValue())));
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
