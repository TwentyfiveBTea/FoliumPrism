package io.foliumprism.worker.protocol;

import io.foliumprism.worker.protocol.CapabilityRegistry.Capability;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class WorkerMainTest {

    private static final String CHANNEL = "4d2088db-4918-41c9-a02a-b74cf1068739";
    private static final String MODULE = "module_" + "1".repeat(64);
    private static final String FILE = "file_" + "2".repeat(64);
    private static final String TASK = "e7f0fc4e-d867-42df-a30e-7b187f995df9";

    private static final String HELLO = """
            {"capability":"VERIFY_INPUT","channel":"%s","frame_bytes":1048576,"input_bytes":13,"module":"%s","seq":1,"task":"%s","type":"HELLO","worker_protocol":1}
            """.formatted(CHANNEL, MODULE, TASK);
    private static final String BEGIN = """
            {"channel":"%s","files":1,"language":21,"module":"%s","seq":2,"task":"%s","type":"BEGIN"}
            """.formatted(CHANNEL, MODULE, TASK);
    private static final String INPUT = """
            {"bytes":13,"channel":"%s","data":"Y2xhc3MgVXNlciB7fQ==","file":"%s","kind":"JAVA","module":"%s","offset":0,"seq":3,"sha256":"e844db918ab5ec9ef4574b9d6ba5252cc6170c2000c4d60d2a89f7123d0d64de","slot":1,"task":"%s","type":"INPUT"}
            """.formatted(CHANNEL, FILE, MODULE, TASK);
    private static final String SEAL = """
            {"channel":"%s","module":"%s","seq":4,"sha256":"c68087d1151c81c07be77ab60469a27978798f571cf7acd4afb340e3b9fa2bc1","task":"%s","type":"SEAL"}
            """.formatted(CHANNEL, MODULE, TASK);

    @Test
    void projectCapabilitySealsJavaFactsAndStillExtractsConfiguration() throws Exception {
        String project = HELLO.replace("VERIFY_INPUT", "PROJECT_V1");
        String output = exchange(project + BEGIN + INPUT + SEAL);
        List<String> lines = output.lines().toList();
        assertTrue(lines.getFirst().contains("PROJECT_V1"));
        assertTrue(lines.get(1).contains("\"code\":\"JAVA_DECLARATION\""));
        assertTrue(lines.get(1).contains("\"name\":\"User\""));
        assertTrue(lines.get(1).contains("\"start\":6"));
        assertTrue(lines.get(2).contains("\"code\":\"JAVA_END\""));
        assertTrue(lines.get(3).contains("\"completed\":1"));
        assertTrue(lines.getLast().contains("\"facts\":2"));
        assertTrue(lines.getLast().contains(digest(lines.get(1) + "\n" + lines.get(2) + "\n")));
        assertFalse(output.contains("class User"));
        String config = INPUT.replace("JAVA", "PROPERTIES");
        String result = exchange(project + BEGIN + config + SEAL.replace(digest(INPUT), digest(config)));
        assertTrue(result.contains("CONFIG_END"));
        assertFalse(result.contains("JAVA_END"));
    }

    @Test
    void mvcFactsAreOptInAndCarryOrderedEvidenceWithoutSourceText() throws Exception {
        String text = """
                import org.springframework.web.bind.annotation.GetMapping;
                @org.springframework.stereotype.Controller("privateBean") class Products {
                    @GetMapping(value = "/private", headers = "Authorization=privateHeader")
                    void load() { other(); }
                    void other() {}
                }
                """;
        String output = analyze("MVC_V1", "JAVA", text);
        assertFalse(output.contains("private"));
        List<String> lines = output.lines().toList();
        assertTrue(lines.getFirst().contains("MVC_V1"));
        assertTrue(lines.get(4).contains("JAVA_CALL"));
        assertTrue(lines.get(5).contains("\"annotation\":\"Controller\",\"attributes\":[]"));
        assertTrue(lines.get(5).contains("\"code\":\"MVC_ANNOTATION\",\"declaration\":0"));
        assertTrue(lines.get(5).contains("\"source\":[]"));
        assertTrue(lines.get(6).contains("\"source\":[0," + text.indexOf('\n') + "]"));
        int start = text.indexOf("\"/private");
        int end = start + "\"/private\"".length();
        assertTrue(lines.get(6).contains("[\"value\"," + start + "," + end + ",\"STRING\",[[" + start + "," + end + "]]]"));
        assertTrue(lines.get(7).contains("\"annotations\":2"));
        assertTrue(lines.get(7).contains("JAVA_END"));
        assertTrue(lines.getLast().contains("\"facts\":7"));
        assertTrue(lines.getLast().contains(digest(String.join("\n", lines.subList(1, 8)) + "\n")));
        String legacy = analyze("PROJECT_V1", "JAVA", text);
        assertFalse(legacy.contains("MVC_ANNOTATION"));
        assertFalse(legacy.contains("annotations"));
        assertTrue(legacy.contains("\"facts\":5"));
        assertTrue(analyze("MVC_V1", "JAVA", "class Order {}").contains("\"annotations\":0"));
        assertTrue(analyze("MVC_V1", "PROPERTIES", "spring.application.name=orders").contains("CONFIG_FIELD"));
    }

    @Test
    void feignNegotiatesClientAnnotationsAlongsideMvcAndConfiguration() throws Exception {
        String text = """
                import org.springframework.cloud.openfeign.FeignClient;
                @FeignClient interface Client {}
                @org.springframework.stereotype.Controller class Products {}
                """;
        List<String> lines = analyze("FEIGN_V1", "JAVA", text).lines().toList();
        assertTrue(lines.getFirst().contains("FEIGN_V1"));
        assertTrue(lines.get(3).contains("\"annotation\":\"FeignClient\",\"attributes\":[]"));
        assertTrue(lines.get(3).contains("\"code\":\"MVC_ANNOTATION\",\"declaration\":0"));
        assertTrue(lines.get(3).contains("\"source\":[0," + text.indexOf('\n') + "]"));
        assertTrue(lines.get(4).contains("\"annotation\":\"Controller\""));
        assertTrue(lines.get(5).contains("\"annotations\":2"));
        assertTrue(lines.get(5).contains("JAVA_END"));
        assertTrue(lines.getLast().contains(digest(String.join("\n", lines.subList(1, 6)) + "\n")));
        assertTrue(analyze("FEIGN_V1", "PROPERTIES", "spring.application.name=orders").contains("CONFIG_FIELD"));
        String legacy = analyze("MVC_V1", "JAVA", text);
        assertFalse(legacy.contains("FeignClient"));
        assertTrue(legacy.contains("\"annotations\":1"));
    }

    @Test
    void feignAttributeFramesContainOnlyKeysFormsAndCoordinates() throws Exception {
        String text = """
                @org.springframework.cloud.openfeign.FeignClient(name = "privateCatalog", path = "/privatePath",
                    contextId = "privateClient", url = "https://private.example.invalid", value = Missing.privateValue)
                interface Client {}
                """;
        String output = analyze("FEIGN_V1", "JAVA", text);
        assertFalse(output.contains("private"));
        String frame = output.lines().filter(line -> line.contains("MVC_ANNOTATION")).findFirst().orElseThrow();
        for (String key : List.of("name", "path", "contextId", "url", "value")) {
            assertTrue(frame.contains("[\"" + key + "\","));
        }
        int start = text.indexOf("Missing.");
        assertTrue(frame.contains("[\"value\"," + start + "," + text.indexOf(')') + ",\"UNKNOWN\",[]]"));
    }

    @Test
    void distinguishesMemoryExhaustionFromInvalidFramesWithoutDisclosingInput() {
        InputStream exhausted = new InputStream() {

            @Override
            public int read() {
                throw new OutOfMemoryError("synthetic_secret");
            }
        };
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (PrintStream output = new PrintStream(data)) {
            assertEquals(3, WorkerMain.execute(new String[0], exhausted, output));
            assertEquals(1, WorkerMain.execute(new String[0], InputStream.nullInputStream(), output));
        }
        assertEquals(0, data.size());
    }

    @Test
    void acceptsOneSealedModuleAndReturnsOnlyVerifiedIdentityAndRange() throws IOException {
        String output = exchange(HELLO + BEGIN + INPUT + SEAL);
        List<String> lines = output.lines().toList();
        assertEquals(4, lines.size());
        assertTrue(lines.getFirst().contains("\"type\":\"READY\""));
        assertTrue(lines.get(1).contains("\"code\":\"INPUT_VERIFIED\",\"end\":13"));
        assertTrue(lines.get(1).contains(FILE));
        assertTrue(lines.get(2).contains("\"completed\":1"));
        assertTrue(lines.getLast().contains("879f511c44f057d295f8db555b7a62c82660b7f5ea2048546ff7dcee61290e3c"));
        assertFalse(output.contains("Y2xhc3MgVXNlciB7fQ=="));
        assertFalse(output.contains("e844db918ab5ec"));
    }

    @Test
    void rejectsUntrustedHelloWithoutEchoingItsContents() {
        for (String hello : List.of("{\"unknown\":\"synthetic_secret\"}\n", HELLO.replace("VERIFY_INPUT", "EXEC"),
                HELLO.replace("1048576", "1048577"), HELLO.replace(":1}", ":2}"), HELLO.replace(":1}", ":1,\"worker_protocol\":1}"),
                HELLO.replace("13,", "134217729,"), HELLO.replace(TASK, "../config"),
                HELLO.stripTrailing() + "{}\n", HELLO.stripTrailing(), " ".repeat(1024 * 1024) + "\n")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            IOException failure = assertThrows(IOException.class, () -> WorkerMain.exchange(
                    new ByteArrayInputStream(hello.getBytes(UTF_8)), output));
            assertFalse(failure.getMessage().contains("synthetic_secret"));
            assertNull(failure.getCause());
            assertEquals(0, output.size());
        }
    }

    @Test
    void rejectsIncompleteOrExtendedStreamsBeforeReturningAnyFact() {
        String cancel = """
                {"channel":"%s","module":"%s","seq":2,"task":"%s","type":"CANCEL"}
                """.formatted(CHANNEL, MODULE, TASK);
        assertThrows(InterruptedIOException.class, () -> exchange(HELLO + cancel));
        for (String sequence : List.of(BEGIN + INPUT, BEGIN + SEAL, BEGIN + INPUT + SEAL + INPUT,
                BEGIN + INPUT + SEAL + "\n", BEGIN + INPUT + SEAL.replace("c68087d1", "c68087d0"),
                BEGIN + INPUT + INPUT + SEAL, cancel + BEGIN, BEGIN.replace("21,", "8,") + INPUT + SEAL)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertThrows(IOException.class, () -> WorkerMain.exchange(
                    new ByteArrayInputStream((HELLO + sequence).getBytes(UTF_8)), output));
            assertEquals(1, output.toString(UTF_8).lines().count());
        }
    }

    @Test
    void rejectsSubstitutionEvenWhenTheSealMatchesTheChangedFrame() throws NoSuchAlgorithmException {
        for (String frame : List.of(INPUT.replace(CHANNEL, TASK), INPUT.replace(TASK, CHANNEL),
                INPUT.replace(FILE, "/user/path"), INPUT.replace(MODULE, "module_" + "2".repeat(64)),
                INPUT.replace("JAVA", "EXEC"), INPUT.replace("\"seq\":3", "\"seq\":4"),
                INPUT.replace("e844db9", "e844da9"), INPUT.replace("\"offset\":0", "\"offset\":1"),
                INPUT.replace("\"slot\":1", "\"slot\":2"), INPUT.replace("Y2xhc3", "A2xhc3"),
                INPUT.replace("\"bytes\":13", "\"bytes\":12"), INPUT.replace("Y2xhc3", "##xhc3"))) {
            String seal = SEAL.replace("c68087d1151c81c07be77ab60469a27978798f571cf7acd4afb340e3b9fa2bc1",
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame.getBytes(UTF_8))));
            assertThrows(IOException.class, () -> exchange(HELLO + BEGIN + frame + seal));
        }
    }

    @Test
    void rejectsUndecodableInputWithOnlyABoundedProblem() throws Exception {
        byte[] invalid = "class User {}".getBytes(UTF_8);
        invalid[0] = (byte) 0xff;
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        String frame = INPUT.replace("e844db918ab5ec9ef4574b9d6ba5252cc6170c2000c4d60d2a89f7123d0d64de",
                HexFormat.of().formatHex(hash.digest(invalid))).replace("Y2xhc3", "/2xhc3");
        String seal = SEAL.replace("c68087d1151c81c07be77ab60469a27978798f571cf7acd4afb340e3b9fa2bc1",
                HexFormat.of().formatHex(hash.digest(frame.getBytes(UTF_8))));
        String output = exchange(HELLO + BEGIN + frame + seal);
        assertTrue(output.contains("\"type\":\"PROBLEM\""));
        assertTrue(output.contains("\"problems\":1"));
        assertTrue(output.contains("\"facts\":0"));
        assertFalse(output.contains("/2xhc3"));
        List<String> linked = exchange(hello("[]") + BEGIN + frame + seal).lines().toList();
        assertTrue(linked.get(1).contains("\"capability\":\"INPUT\""));
        assertTrue(linked.get(1).contains("\"code\":\"INPUT_REJECTED\""));
        assertTrue(linked.get(1).contains("\"payload\":{}"));
        assertTrue(linked.getLast().contains(digest(linked.get(1) + "\n")));
    }

    @Test
    void reportsOnlyApprovedFieldsAfterSealingAndCountsTheWholeProjection() throws Exception {
        String secret = "synthetic_secret";
        String text = "spring.application.name=products\r\npassword=" + secret;
        String output = configuration(text);
        List<String> frames = output.lines().toList();
        assertEquals(5, frames.size());
        assertTrue(frames.getFirst().contains("CONFIG_V1"));
        assertTrue(frames.get(1).contains("\"code\":\"CONFIG_FIELD\",\"end\":32"));
        assertTrue(frames.get(1).contains("\"value\":\"products\""));
        assertTrue(frames.get(2).contains("\"code\":\"CONFIG_END\",\"count\":1"));
        assertTrue(frames.getLast().contains("\"facts\":2"));
        assertTrue(frames.getLast().contains(digest(frames.get(1) + "\n" + frames.get(2) + "\n")));
        assertFalse(output.contains(secret));
        assertFalse(output.contains(digest(text)));
        assertTrue(configuration("").contains("\"count\":0"));
        String refused = configuration("spring.config.import=private");
        assertTrue(refused.contains("\"code\":\"CONFIG_REJECTED\""));
        assertTrue(refused.contains("\"problems\":1"));
        assertFalse(refused.contains("private"));
    }

    @Test
    void countsUtf8InputBytesAndReturnsUtf16DeclarationOffsets() throws Exception {
        String prefix = "\uFEFF#中文😀\r\n";
        String declaration = "spring.application.name=products";
        String output = configuration(prefix + declaration + "\r\n");
        String field = output.lines().toList().get(1);
        assertTrue(field.contains("\"start\":" + prefix.length() + ","));
        assertTrue(field.contains("\"end\":" + (prefix.length() + declaration.length()) + ","));
        assertTrue(field.contains("\"value\":\"products\""));
        assertFalse(output.contains("中文"));
    }

    @Test
    void prismLinkAcknowledgesExactlyTheRequestedVersions() throws IOException {
        for (String pairs : List.of("[]", "[[\"JAVA\",1]]",
                "[[\"CONFIG\",1],[\"JAVA\",1],[\"OPEN_FEIGN\",1],[\"SPRING_MVC\",1]]")) {
            String ready = exchange(hello(pairs) + BEGIN + INPUT + SEAL).lines().findFirst().orElseThrow();
            assertEquals("{\"capabilities\":" + pairs + ",\"channel\":\"" + CHANNEL + "\",\"java\":\""
                    + Runtime.version() + "\",\"module\":\"" + MODULE + "\",\"protocol\":\"PrismLink\","
                    + "\"seq\":1,\"task\":\"" + TASK + "\",\"type\":\"READY\",\"version\":1}", ready);
        }
    }

    @Test
    void invalidOrMixedHandshakesFailBeforeReadyWithoutFallback() {
        String valid = hello("[[\"JAVA\",1]]");
        for (String request : List.of(
                valid.replace("PrismLink", "prismlink"), valid.replace("\"version\":1", "\"version\":2"),
                valid.replace("\"version\":1", "\"worker_protocol\":1"),
                valid.replace("\"version\":1", "\"version\":1,\"worker_protocol\":1"),
                valid.replace("\"channel\"", "\"capability\":\"PROJECT_V1\",\"channel\""),
                valid.replace("\"capabilities\"", "\"capability\""),
                HELLO.replace("\"seq\":1", "\"protocol\":\"PrismLink\",\"seq\":1"),
                hello("null"), hello("[\"JAVA\"]"), hello("[[\"JAVA\",1.0]]"), hello("[[\"JAVA\",2]]"),
                hello("[[\"JAVA\",1],[\"JAVA\",1]]"), hello("[[\"JAVA\",1],[\"CONFIG\",1]]"),
                hello("[[\"SPRING_MVC\",1]]"), hello("[[\"OPEN_FEIGN\",1]]"),
                hello("[[\"FEIGN_V1\",1]]"), hello("[[\"INPUT\",1]]"))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertThrows(IOException.class, () -> WorkerMain.exchange(
                    new ByteArrayInputStream(request.getBytes(UTF_8)), output));
            assertEquals(0, output.size());
        }
    }

    /**
     * 合法数量允许进入首个槽位并接受取消，超量时必须在读取槽位前拒绝
     */
    @Test
    void checksFileLimitsIndependentlyForPrismLinkAndLegacy() {
        String cancel = """
                {"channel":"%s","module":"%s","seq":3,"task":"%s","type":"CANCEL"}
                """.formatted(CHANNEL, MODULE, TASK);
        for (String handshake : List.of(hello("[]"), HELLO)) {
            int limit = handshake.equals(HELLO) ? 10_000 : 20_000;
            String exact = BEGIN.replace("\"files\":1", "\"files\":" + limit);
            String over = BEGIN.replace("\"files\":1", "\"files\":" + (limit + 1));
            assertThrows(InterruptedIOException.class, () -> exchange(handshake + exact + cancel));
            assertThrowsExactly(IOException.class, () -> exchange(handshake + over + cancel));
        }
    }

    @Test
    void prismLinkStillRequiresACompleteUninterruptedSeal() throws IOException {
        String hello = hello("[[\"JAVA\",1]]");
        String cancel = BEGIN.replace("\"files\":1,\"language\":21,", "").replace("BEGIN", "CANCEL");
        assertThrows(InterruptedIOException.class, () -> exchange(hello + cancel));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> WorkerMain.exchange(
                new ByteArrayInputStream((hello + BEGIN + INPUT + SEAL + INPUT).getBytes(UTF_8)), output));
        assertEquals(1, output.toString(UTF_8).lines().count());
    }

    @Test
    void prismLinkDispatchesOnlyConfigurationAndVerifiesOtherSlots() throws Exception {
        String pairs = "[[\"CONFIG\",1]]";
        String enabled = linked(pairs, "PROPERTIES", "spring.application.name=orders\npassword=private");
        assertTrue(enabled.contains("\"capability\":\"CONFIG\""));
        assertTrue(enabled.contains("\"code\":\"CONFIG_FIELD\""));
        assertTrue(enabled.contains("\"payload\":{\"end\":30,\"key\":\"spring.application.name\""));
        assertTrue(enabled.contains("\"value\":\"orders\""));
        assertTrue(enabled.contains("\"code\":\"CONFIG_END\""));
        assertTrue(enabled.contains("\"facts\":2"));
        assertFalse(enabled.contains("private"));
        String refused = linked(pairs, "PROPERTIES", "spring.config.import=private");
        assertTrue(refused.contains("\"code\":\"CONFIG_REJECTED\""));
        assertTrue(refused.contains("\"problems\":1"));
        assertFalse(refused.contains("private"));
        String verified = linked(pairs, "JAVA", "class Order {}");
        assertTrue(verified.contains("\"capability\":\"INPUT\""));
        assertTrue(verified.contains("\"code\":\"INPUT_VERIFIED\""));
        assertFalse(verified.contains("JAVA_END"));
        assertTrue(linked("[]", "YAML", "spring: {}").contains("\"code\":\"INPUT_VERIFIED\""));
    }

    @Test
    void prismLinkParsesJavaOnceWithIndependentlySelectedFrameworks() throws Exception {
        String source = """
                @org.springframework.cloud.openfeign.FeignClient(name = "private") interface Client {}
                @org.springframework.stereotype.Controller class Products {
                    @org.springframework.web.bind.annotation.PutMapping void save() { other(); }
                    void other() {}
                }
                """;
        String java = "[[\"JAVA\",1]]";
        String language = linked(java, "JAVA", source);
        assertTrue(language.contains("\"code\":\"JAVA_DECLARATION\""));
        assertTrue(language.contains("\"code\":\"JAVA_CALL\""));
        assertTrue(language.contains("\"counts\":{}"));
        assertFalse(language.contains("MVC_ANNOTATION"));
        assertTrue(linked(java, "YAML", "spring: {}").contains("INPUT_VERIFIED"));
        String feign = linked("[[\"JAVA\",1],[\"OPEN_FEIGN\",1]]", "JAVA", source);
        assertTrue(feign.contains("\"counts\":{\"OPEN_FEIGN\":1}"));
        assertFalse(feign.contains("Controller"));
        assertFalse(feign.contains("PutMapping"));
        String mvc = linked("[[\"JAVA\",1],[\"SPRING_MVC\",1]]", "JAVA", source);
        assertTrue(mvc.contains("\"counts\":{\"SPRING_MVC\":2}"));
        assertTrue(mvc.contains("PutMapping"));
        assertFalse(mvc.contains("FeignClient"));
        String both = "[[\"JAVA\",1],[\"OPEN_FEIGN\",1],[\"SPRING_MVC\",1]]";
        String all = linked(both, "JAVA", source);
        assertTrue(all.contains("\"counts\":{\"OPEN_FEIGN\":1,\"SPRING_MVC\":2}"));
        assertFalse(all.contains("\"annotations\""));
        assertFalse(all.contains("private"));
        assertEquals(1, all.lines().filter(line -> line.contains("JAVA_END")).count());
        assertEquals(1, all.lines().filter(line -> line.contains("MVC_ANNOTATION")
                && line.contains("\"capability\":\"OPEN_FEIGN\"")).count());
        assertEquals(2, all.lines().filter(line -> line.contains("MVC_ANNOTATION")
                && line.contains("\"capability\":\"SPRING_MVC\"")).count());
        assertTrue(linked(both, "JAVA", "class User {}").contains("\"counts\":{\"OPEN_FEIGN\":0,\"SPRING_MVC\":0}"));
    }

    @Test
    void registeredTestCapabilitySharesTheWireAndJavaInputWithoutChangingLanguageFacts() throws Exception {
        Capability details = new Capability("DETAILS", 2, Map.of("JAVA", 1), Set.of("JAVA"), Set.of("SIZE"),
                Set.of(), (kind, files, ids, check) -> (file, output) -> {
                    assertTrue(files.get(file).isReadOnly());
                    output.send("FACT", "DETAILS", "SIZE", Map.of("length", files.get(file).remaining()));
                });
        Capability java = CapabilityRegistry.BUILTIN.select(List.of(List.of("JAVA", 1))).get("JAVA");
        String request = hello("[[\"DETAILS\",2],[\"JAVA\",1]]") + BEGIN + INPUT + SEAL;
        assertThrows(IOException.class, () -> exchange(request));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        WorkerMain.exchange(new ByteArrayInputStream(request.getBytes(UTF_8)), output,
                new CapabilityRegistry(java, details));
        List<String> lines = output.toString(UTF_8).lines().toList();
        assertTrue(lines.getFirst().contains("[[\"DETAILS\",2],[\"JAVA\",1]]"));
        assertTrue(lines.get(1).contains("JAVA_DECLARATION"));
        assertTrue(lines.get(2).contains("\"counts\":{}"));
        assertTrue(lines.get(3).contains("\"capability\":\"DETAILS\""));
        assertTrue(lines.get(3).contains("\"payload\":{\"length\":13}"));
        assertTrue(lines.getLast().contains("\"facts\":3"));
        assertTrue(lines.getLast().contains(digest(String.join("\n", lines.subList(1, 4)) + "\n")));
    }

    @Test
    void extractorCannotForgeOwnershipFrameTypeCodeOrEnvelope() {
        for (Extractor.Prepared invalid : List.<Extractor.Prepared>of(
                (file, out) -> out.send("FACT", "INPUT", "INPUT_VERIFIED", Map.of()),
                (file, out) -> out.send("FACT", "DETAILS", "UNDECLARED", Map.of()),
                (file, out) -> out.send("PROBLEM", "DETAILS", "SIZE", Map.of()),
                (file, out) -> out.send("DONE", "DETAILS", "SIZE", Map.of()),
                (file, out) -> out.send("FACT", "DETAILS", "SIZE", Map.of("seq", 100)),
                (file, out) -> out.send("FACT", "DETAILS", "SIZE", Map.of("file", "another")))) {
            Capability details = new Capability("DETAILS", 2, Map.of(), Set.of("JAVA"), Set.of("SIZE"),
                    Set.of(), (kind, files, ids, check) -> invalid);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            String request = hello("[[\"DETAILS\",2]]") + BEGIN + INPUT + SEAL;
            assertThrows(IOException.class, () -> WorkerMain.exchange(new ByteArrayInputStream(request.getBytes(UTF_8)),
                    output, new CapabilityRegistry(details)));
            assertEquals(1, output.toString(UTF_8).lines().count());
        }
    }

    @Test
    void problemAndFactShareOneOrderedDigestAcrossMixedSlots() throws Exception {
        String pairs = "[[\"CONFIG\",1],[\"JAVA\",1]]";
        String java = request(hello(pairs), "JAVA", "class Broken {").lines().toList().get(2);
        String config = request(hello(pairs), "YAML", "").lines().toList().get(2)
                .replace("\"seq\":3", "\"seq\":4").replace("\"slot\":1", "\"slot\":2").replace(FILE, "file_" + "3".repeat(64));
        String input = java + "\n" + config + "\n";
        String sequence = hello(pairs).replace("\"input_bytes\":13", "\"input_bytes\":14")
                + BEGIN.replace("\"files\":1", "\"files\":2") + input
                + SEAL.replace("\"seq\":4", "\"seq\":5").replace(digest(INPUT), digest(input));
        List<String> lines = exchange(sequence).lines().toList();
        assertEquals(6, lines.size());
        assertTrue(lines.get(1).contains("\"capability\":\"JAVA\""));
        assertTrue(lines.get(1).contains("\"code\":\"JAVA_REJECTED\""));
        assertTrue(lines.get(1).contains("\"payload\":{\"reason\":\"SYNTAX_ERROR\"}"));
        assertTrue(lines.get(2).contains("\"completed\":1"));
        assertTrue(lines.get(3).contains("\"code\":\"CONFIG_END\""));
        assertTrue(lines.get(4).contains("\"completed\":2"));
        assertTrue(lines.getLast().contains("\"facts\":1"));
        assertTrue(lines.getLast().contains("\"problems\":1"));
        assertTrue(lines.getLast().contains(digest(lines.get(1) + "\n" + lines.get(3) + "\n")));
    }

    private static String configuration(String text) throws Exception {
        return analyze("CONFIG_V1", "PROPERTIES", text);
    }

    private static String analyze(String capability, String kind, String text) throws Exception {
        return exchange(request(HELLO.replace("VERIFY_INPUT", capability), kind, text));
    }

    private static String request(String handshake, String kind, String text) throws Exception {
        byte[] bytes = text.getBytes(UTF_8);
        String hello = handshake.replace("13,", bytes.length + ",");
        String input = INPUT.replace("JAVA", kind).replace("13,", bytes.length + ",")
                .replace("Y2xhc3MgVXNlciB7fQ==", Base64.getEncoder().encodeToString(bytes))
                .replace(digest("class User {}"), digest(text));
        return hello + BEGIN + input + SEAL.replace(digest(INPUT), digest(input));
    }

    private static String digest(String value) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
    }

    private static String exchange(String request) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        WorkerMain.exchange(new ByteArrayInputStream(request.getBytes(UTF_8)), output);
        return output.toString(UTF_8);
    }

    private static String hello(String pairs) {
        return HELLO.replace("\"capability\":\"VERIFY_INPUT\"", "\"capabilities\":" + pairs)
                .replace("\"seq\":1", "\"protocol\":\"PrismLink\",\"seq\":1")
                .replace("\"worker_protocol\"", "\"version\"");
    }

    private static String linked(String pairs, String kind, String text) throws Exception {
        return exchange(request(hello(pairs), kind, text));
    }
}
