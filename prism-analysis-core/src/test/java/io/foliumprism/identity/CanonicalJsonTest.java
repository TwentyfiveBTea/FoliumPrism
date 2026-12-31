package io.foliumprism.identity;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CanonicalJsonTest {

    @Test
    void preservesUnicodeAndArrayOrderWhileSortingObjectKeysByUtf16() {
        Map<String, Object> data = Map.of(
                "\ue000", List.of(9_007_199_254_740_991L, -9_007_199_254_740_991L),
                "🧭", Arrays.asList(true, false, null, "é", "é"),
                "a", Map.of("z", "\b\f\t\r\n\u000f\u001a", "Z", "\"\\/"));

        String expected = """
                {"a":{"Z":"\\"\\\\/","z":"\\b\\f\\t\\r\\n\\u000f\\u001a"},"🧭":[true,false,null,"é","é"],\
                "\ue000":[9007199254740991,-9007199254740991]}""";
        assertArrayEquals(expected.getBytes(UTF_8), CanonicalJson.bytes(data));
        int length = expected.getBytes(UTF_8).length;
        assertEquals(length, CanonicalJson.sizeWithin(data, length));
        assertEquals(-1, CanonicalJson.sizeWithin(data, length - 1));
        assertEquals(-1, CanonicalJson.sizeWithin(List.of("x".repeat(64 * 1024)), 1024));
    }

    @Test
    void rejectsNonJsonTypesDuplicateNamesUnsafeNumbersAndUnpairedSurrogates() {
        Map<String, Object> duplicates = new IdentityHashMap<>();
        duplicates.put(new String("a"), null);
        duplicates.put(new String("a"), 1);
        for (Object invalid : List.of(duplicates, Map.of(1, 2), 1.0, Float.NaN, Long.MIN_VALUE,
                9_007_199_254_740_992L, -9_007_199_254_740_992L, BigInteger.TEN.pow(20),
                new Object(), "\ud800", Map.of("\udc00", "value"))) {
            assertThrows(IllegalArgumentException.class, () -> CanonicalJson.bytes(invalid));
        }
    }

    @Test
    void distinguishesRawBytesFromJsonWithoutConsumingTheReadOnlyBuffer() {
        ByteBuffer raw = ByteBuffer.wrap("_abc_".getBytes(UTF_8), 1, 3).asReadOnlyBuffer();
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", CanonicalJson.raw(raw));
        assertEquals(1, raw.position());
        assertEquals(4, raw.limit());
        assertEquals("6cc43f858fbb763301637b5af970e2a46b46f461f27e5a0f41e009c59b827b25", CanonicalJson.hash("abc"));
        List<?> projection = List.of(List.of("spring.application.name", 0, "KNOWN", "products", 0, 32));
        assertEquals(55, CanonicalJson.bytes(projection).length);
        assertEquals("3a4f5ebff942c481bcc87b8dcff7379bb32e4cb4cc2f9415ea5ca8ef2edced49",
                CanonicalJson.hash(projection));
    }

    @Test
    void sortsSetsByUnsignedEncodedBytesAndDetectsCanonicalDuplicates() {
        List<String> input = List.of("🧭", "\ue000", "a", "\t");
        assertEquals(List.of("\t", "a", "\ue000", "🧭"), CanonicalJson.sortedUnique(input));
        assertEquals("🧭", input.getFirst());
        assertEquals(List.of(1, 2), CanonicalJson.sortedSet(List.of(2, 1, 2)));
        assertThrows(IllegalArgumentException.class,
                () -> CanonicalJson.sortedUnique(List.of(List.of(1), List.of(1L))));
    }

    @Test
    void parsesExactlyOneStrictUtf8JsonValueWithoutLosingDuplicateKeys() {
        String formatted = " { \"a\" : [null, -0, 1, true, \"🧭\"] }\n";
        Object parsed = CanonicalJson.parse(formatted.getBytes(UTF_8));
        assertEquals("{\"a\":[null,0,1,true,\"🧭\"]}", new String(CanonicalJson.bytes(parsed), UTF_8));
        for (String invalid : List.of("", "\ufeff{}", "{}{}", "0 true", "{\"a\":[{\"k\":null,\"\\u006b\":1}]}",
                "\"\\ud800\"", "{\"\\udc00\":0}", "{\"a\":1,}", "1.0", "1e0", "9007199254740992",
                "-9007199254740992", "1".repeat(100), "[".repeat(49) + "]".repeat(49))) {
            assertThrows(IllegalArgumentException.class, () -> CanonicalJson.parse(invalid.getBytes(UTF_8)));
        }
        byte[] malformed = {'"', (byte) 0xc0, (byte) 0xaf, '"'};
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.parse(malformed));
    }

    @Test
    void enforcesDepthAndStringByteLimitsWithoutCountingUtf16UnitsAsBytes() {
        String limit = "🧭".repeat(32 * 1024);
        assertArrayEquals(("\"" + limit + "\"").getBytes(UTF_8), CanonicalJson.bytes(limit));
        List<?> nested = List.of(limit);
        for (int depth = 1; depth < 48; depth++) {
            nested = List.of(nested);
        }
        List<?> allowed = nested;
        assertDoesNotThrow(() -> CanonicalJson.bytes(allowed));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.bytes(List.of(allowed)));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.bytes(Map.of(limit + "x", 1)));
    }

    @Test
    void limitsTheWholeJsonFrameBeforeParsing() {
        byte[] document = (" ".repeat(1024 * 1024 - 1) + "1").getBytes(UTF_8);
        assertEquals(1, CanonicalJson.parse(document));
        byte[] oversize = Arrays.copyOf(document, document.length + 1);
        oversize[document.length] = ' ';
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.parse(oversize));
    }
}
