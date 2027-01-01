package io.foliumprism.worker.protocol;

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

    private static String configuration(String text) throws Exception {
        return analyze("CONFIG_V1", "PROPERTIES", text);
    }

    private static String analyze(String capability, String kind, String text) throws Exception {
        byte[] bytes = text.getBytes(UTF_8);
        String hello = HELLO.replace("VERIFY_INPUT", capability).replace("13,", bytes.length + ",");
        String input = INPUT.replace("JAVA", kind).replace("13,", bytes.length + ",")
                .replace("Y2xhc3MgVXNlciB7fQ==", Base64.getEncoder().encodeToString(bytes))
                .replace(digest("class User {}"), digest(text));
        return exchange(hello + BEGIN + input + SEAL.replace(digest(INPUT), digest(input)));
    }

    private static String digest(String value) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
    }

    private static String exchange(String request) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        WorkerMain.exchange(new ByteArrayInputStream(request.getBytes(UTF_8)), output);
        return output.toString(UTF_8);
    }
}
