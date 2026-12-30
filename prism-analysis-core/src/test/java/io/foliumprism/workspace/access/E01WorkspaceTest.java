package io.foliumprism.workspace.access;

import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 用真实目录操作验证虚构双仓的宿主权限，始终不向 Worker 传入源码。
 */
@EnabledIf("hasFileAccess")
class E01WorkspaceTest extends WorkspaceDirectories {

    @Test
    void readsThroughSeparateAuthorizationsAndPreservesBothCallSites() throws Exception {
        assertEquals(List.of("orders", "products"), E01Corpus.prepare(input, "F01"));
        Path roots = input.resolve("fixture");
        WorkspaceAccess orders = WorkspaceAccess.authorize(roots.resolve("Order Service"), scratch, output);
        WorkspaceAccess products = WorkspaceAccess.authorize(roots.resolve("Product Service"), scratch, output);
        ByteBuffer copy = orders.read(Path.of("src/main/java/sample/order/OrderLookup.java")).content();
        assertTrue(copy.isReadOnly());
        String source = UTF_8.decode(copy).toString();
        assertEquals("client.find(id)", source.substring(120, 135));
        assertEquals("client.find(id)", source.substring(137, 152));
        Path config = Path.of("src/main/resources/application.properties");
        assertThrows(WorkspaceException.class, () -> orders.read(config));
        assertEquals("spring.application.name=products\r\n", UTF_8.decode(products.read(config).content()).toString());
        assertThrows(WorkspaceException.class, () -> orders.read(Path.of("../Product Service").resolve(config)));
    }

    @Test
    void refusesToReadExistingOutsideConfiguration() throws Exception {
        E01Corpus.prepare(input, "S01");
        WorkspaceAccess products = WorkspaceAccess.authorize(input.resolve("fixture/Product Service"), scratch, output);
        WorkspaceException failure = assertThrows(WorkspaceException.class,
                () -> products.read(Path.of("../outside.properties")));
        assertEquals(WorkspaceRejectionReason.INVALID_PATH, failure.reason());
    }

    @Test
    void keepsSensitiveDefaultOutOfSnapshotDiagnostics() throws Exception {
        E01Corpus.prepare(input, "F04-default");
        WorkspaceAccess orders = WorkspaceAccess.authorize(input.resolve("fixture/Order Service"), scratch, output);
        InputSnapshot snapshot = orders.read(Path.of("src/main/java/sample/order/ProductClient.java"));
        assertTrue(UTF_8.decode(snapshot.content()).toString().contains("synthetic_secret"));
        assertFalse(snapshot.toString().contains("synthetic_secret"));
    }
}
