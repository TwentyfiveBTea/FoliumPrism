package io.foliumprism.workspace.project;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.model.Basis;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EndpointCatalogTest {

    private static final HttpMethods GET = HttpMethods.of("GET");
    private static final List<String> TEMPLATE = List.of("products", "{}");
    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));

    @Test
    void serviceMethodAndEntireTemplateIdentifyAnImmutableGroupRegardlessOfInputOrder() {
        SemanticRecord read = endpoint("read", "products", GET, "/products/{sku}");
        SemanticRecord other = endpoint("other", "products", GET, "/other/{id}");
        SemanticRecord post = endpoint("update", "products", HttpMethods.of("POST"), "/products/{id}");
        SemanticRecord remote = endpoint("copy", "archive", GET, "/products/{id}");
        List<SemanticRecord> records = List.of(read, other, post, remote);
        EndpointCatalog catalog = new EndpointCatalog(records, () -> {}, diagnostic -> fail());
        EndpointCatalog reversed = new EndpointCatalog(records.reversed(), () -> {}, diagnostic -> fail());
        assertEquals(3, catalog.list("products").size());
        assertEquals(reversed.list("products"), catalog.list("products"));
        assertEquals(List.of(read), catalog.find("products", GET, TEMPLATE));
        assertEquals(List.of(remote), catalog.list("archive"));
        assertTrue(catalog.find("missing", GET, TEMPLATE).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> catalog.list("archive").clear());
    }

    @Test
    void duplicateMappingsUseCaseInsensitiveHeaderNamesAndMediaButPreserveValuesAndSources() {
        Condition header = new Condition("HEADER.X-Mode", "=", "detail", true, "first");
        Condition alias = new Condition("HEADER.x-mode", "=", "detail", true, "second");
        Condition different = new Condition("HEADER.X-Mode", "=", "Detail", true, "third");
        Condition media = new Condition("CONSUMES", "=", "application/json", true, "json");
        Condition upper = new Condition("CONSUMES", "=", "Application/JSON", true, "upper");
        SemanticRecord a = endpoint("a", "shop", GET, "/products/{sku}", header, media);
        SemanticRecord b = endpoint("b", "shop", GET, "/products/{id}", alias, upper);
        SemanticRecord c = endpoint("c", "shop", GET, "/products/{id}", different, media);
        EndpointCatalog catalog = new EndpointCatalog(List.of(a, b, c), () -> {}, ignored -> {});
        assertTrue(catalog.conflicting(a.id()));
        assertTrue(catalog.conflicting(b.id()));
        assertFalse(catalog.conflicting(c.id()));
        assertTrue(((Entity) b.fact()).conditions().containsAll(List.of(alias, upper)));
    }

    @Test
    void equivalentConditionsFromDistinctHandlersConflictWithoutHidingUncertainEntries() {
        Condition detail = new Condition("HEADER.X-Mode", "=", "detail", true, "first");
        Condition duplicate = new Condition("HEADER.X-Mode", "=", "detail", true, "second");
        Condition unknown = new Condition("HEADER.X-Mode", "=", null, false, "third");
        Condition brief = new Condition("HEADER.X-Mode", "=", "brief", true, "fourth");
        SemanticRecord a = endpoint("a", "shop", GET, "/products/{sku}", detail);
        SemanticRecord b = endpoint("b", "shop", GET, "/products/{id}", duplicate);
        List<SemanticRecord> records = List.of(a, b,
                endpoint("c", "shop", GET, "/products/{sku}", unknown),
                endpoint("d", "shop", GET, "/products/{sku}", unknown),
                endpoint("e", "shop", GET, "/products/{sku}", brief),
                endpoint("f", "shop", GET, "/products/{sku}/", detail),
                endpoint("g", "shop", GET, "/products//{sku}", detail),
                endpoint("h", "shop", HttpMethods.unknown(), "/products/{sku}", detail),
                endpoint("i", "shop", HttpMethods.unknown(), "/products/{sku}", detail));
        List<SemanticRecord> diagnostics = new ArrayList<>();
        EndpointCatalog catalog = new EndpointCatalog(records, () -> {}, diagnostics::add);
        assertEquals(9, catalog.list("shop").size());
        assertEquals(5, catalog.find("shop", GET, TEMPLATE).size());
        List<String> pair = List.of(a.id(), b.id()).stream().sorted().toList();
        assertEquals(pair, diagnostics.stream().map(record -> (ModelDiagnostic) record.fact())
                .filter(item -> item.code() == TaskCode.BINDING_CONFLICT).map(ModelDiagnostic::subjectId).sorted().toList());
        for (SemanticRecord diagnostic : diagnostics) {
            assertEquals(pair, diagnostic.basis().dependencies().stream().map(Basis.Dependency::id).toList());
        }
    }

    @Test
    void knownConditionFilterIgnoresEvidenceOrderAndKeepsRepeatedExpansionsOfOneMethod() {
        Condition mode = new Condition("HEADER.X-Mode", "=", "detail", true, "header");
        Condition id = new Condition("PARAM.id", "PRESENT", "id", true, "parameter");
        SemanticRecord first = endpoint("read", "shop", GET, "/products/{sku}", mode, id);
        SemanticRecord second = version.record(Entity.endpoint("read", List.of(0, 1), "controller", "shop",
                GET, List.of("/products", "/{id}"), List.of(id, mode)));
        SemanticRecord unknown = endpoint("other", "shop", GET, "/products/{sku}", id,
                new Condition("HEADER.X-Mode", "=", null, false, "restricted"));
        EndpointCatalog catalog = new EndpointCatalog(List.of(first, second, unknown), () -> {}, diagnostic -> fail());
        assertEquals(2, catalog.find("shop", GET, TEMPLATE,
                new EndpointCatalog.Constraint("HEADER.X-Mode", "=", "detail")).size());
        assertEquals(3, catalog.find("shop", GET, TEMPLATE,
                new EndpointCatalog.Constraint("PARAM.id", "PRESENT", "id")).size());
    }

    private SemanticRecord endpoint(String owner, String service, HttpMethods methods, String path,
                                    Condition... conditions) {
        return version.record(Entity.endpoint(owner, List.of(0, 0), "controller", service,
                methods, List.of(path), List.of(conditions)));
    }
}
