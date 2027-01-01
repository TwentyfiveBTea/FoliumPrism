package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.*;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.SourceText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.*;

import static io.foliumprism.api.task.enums.ResourceLimit.OPTIONS;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.model.entity.enums.AddressKind.SERVICE;
import static io.foliumprism.resolution.enums.Verdict.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.*;
import static io.foliumprism.workspace.enums.ConfigCoverage.COMPLETE;
import static io.foliumprism.workspace.enums.ProjectionState.KNOWN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class FeignResolverTest {

    private static final List<Integer> SLOT = List.of(1, 0);

    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final List<SemanticRecord> services = new ArrayList<>();
    private final List<SemanticRecord> endpoints = new ArrayList<>();
    private final Map<String, SemanticRecord> records = new HashMap<>();
    private final List<SemanticRecord> results = new ArrayList<>();

    private String caller = "caller";
    private TaskBudget budget = TaskBudget.defaults();
    private Set<String> incomplete = Set.of();
    private Runnable check = () -> {};

    @Test
    void sameNameInDifferentRepositoriesKeepsBothSourcesAndIgnoresOtherEnvironments() throws WorkspaceException {
        String first = service("products", "local", "shop", "old");
        String second = service("catalog", "local", null, "shop");
        service("other", "dev", "shop", null);
        Decision decision = resolve("shop", SERVICE, TARGET_SERVICE);
        assertEquals(CANDIDATE, decision.state());
        assertEquals("AMBIGUOUS_SERVICE", decision.reason());
        assertEquals(2, decision.options().size());
        assertEquals(List.of("BINDING"), option(decision, first).reasons());
        assertEquals(List.of("APPLICATION_NAME"), option(decision, second).reasons());
        assertEquals(2, option(decision, first).sourceEvidenceIds().size());
        assertEquals(1, option(decision, second).sourceEvidenceIds().size());
        assertEquals("MISSING_SOURCE", resolve("old", SERVICE, TARGET_SERVICE).reason());
    }

    @Test
    void missingIdentityIsDistinctFromMissingSourceAndDoesNotGuessDirectories() throws WorkspaceException {
        caller = service("caller", "local", null, null);
        assertEquals("MISSING_SOURCE", resolve("shop", SERVICE, TARGET_SERVICE).reason());
        service("shop", "local", null, null);
        Decision missing = resolve("shop", SERVICE, TARGET_SERVICE);
        assertEquals(UNRESOLVED, missing.state());
        assertEquals("UNKNOWN_SERVICE", missing.reason());
        assertTrue(missing.options().isEmpty());
        service("catalog", "local", null, "shop");
        Decision partial = resolve("shop", SERVICE, TARGET_SERVICE);
        assertFalse(partial.complete());
        assertEquals(CANDIDATE, partial.state());
    }

    @Test
    void selectsExactEffectiveNameAndNotContextId() throws WorkspaceException {
        String id = service("products", "local", null, "Shop");
        service("catalog", "local", "other", null);
        Decision decision = resolve("Shop", SERVICE, TARGET_SERVICE);
        assertEquals(RESOLVED, decision.state());
        assertEquals("APPLICATION_NAME", decision.reason());
        assertEquals(id, decision.options().getFirst().targetId());
        assertEquals(UNRESOLVED, resolve("shop", SERVICE, TARGET_SERVICE).state());
    }

    @ParameterizedTest
    @CsvSource({
            "shop,DIRECT,DIRECT_EXTERNAL",
            "shop,UNKNOWN,UNKNOWN_ADDRESS",
            "${catalog.name},SERVICE,MISSING_CONFIG",
            "${catalog.name:shop},SERVICE,MISSING_CONFIG",
            "${catalog.name:shop},UNKNOWN,UNKNOWN_ADDRESS"
    })
    void addressOrMissingReferenceStopsServiceLookup(String name, AddressKind address, String reason)
            throws WorkspaceException {
        service("products", "local", "shop", null);
        Decision target = resolve(name, address, TARGET_SERVICE);
        assertEquals(UNRESOLVED, target.state());
        assertEquals(reason, target.reason());
        assertTrue(target.options().isEmpty());
        assertFalse(target.data().toString().contains("shop"));
        Decision http = resolve(name, address, HTTP_MATCH);
        assertEquals(UNRESOLVED, http.state());
        assertEquals(reason, http.reason());
        assertTrue(http.options().isEmpty());
    }

    @Test
    void recordsTargetAndAllKnownReasonsWithoutMakingExclusionsReachable() throws WorkspaceException {
        String id = service("products", "local", "shop", null);
        String other = service("other", "local", "catalog", null);
        String get = endpoint(id, "/items/{sku}", "GET");
        String post = endpoint(id, "/items/{sku}", "POST");
        String about = endpoint(id, "/about", "GET");
        String foreign = endpoint(other, "/items/{code}", "GET");
        endpoint(other, "/unrelated", "GET");
        Decision decision = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals(RESOLVED, decision.state());
        assertEquals("UNIQUE", decision.reason());
        assertEquals(4, decision.options().size());
        assertEquals(ACCEPT, option(decision, get).verdict());
        assertExcluded(decision, post, "METHOD");
        assertExcluded(decision, about, "PATH");
        assertExcluded(decision, foreign, "SERVICE");
        SemanticRecord service = results.getFirst();
        SemanticRecord match = results.getLast();
        assertTrue(match.basis().dependencies().stream().anyMatch(item -> item.id().equals(service.id())));
        for (Option item : decision.options()) {
            assertFalse(item.sourceEvidenceIds().isEmpty());
            assertTrue(match.basis().evidence().containsAll(item.sourceEvidenceIds()));
        }
    }

    @Test
    void serviceAmbiguityAndMissingCoveragePreventUniqueHttpResolution() throws WorkspaceException {
        String id = service("products", "local", "shop", null);
        endpoint(id, "/items/{sku}", "GET");
        incomplete = Set.of(id);
        Decision partial = resolve("shop", SERVICE, HTTP_MATCH);
        assertFalse(partial.complete());
        assertEquals(CANDIDATE, partial.state());

        incomplete = Set.of();
        service("other", "local", "shop", null);
        Decision ambiguous = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals("AMBIGUOUS_SERVICE", ambiguous.reason());
        assertEquals(CANDIDATE, ambiguous.state());
        assertTrue(ambiguous.complete());
        assertEquals(POSSIBLE, ambiguous.options().getFirst().verdict());
    }

    @Test
    void otherServiceCannotLookEligibleBecauseOfUnverifiedHeaders() throws WorkspaceException {
        String shop = service("products", "local", "shop", null);
        String other = service("other", "local", "catalog", null);
        endpoint(shop, "/items/{sku}", "GET");
        String foreign = endpoint(other, "/items/{id}", "GET",
                new Condition("HEADER.X-Mode", "=", "detail", true, "header"));
        endpoint(other, "/items/{id}", "POST");
        Decision match = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals(RESOLVED, match.state());
        assertEquals(2, match.options().size());
        assertExcluded(match, foreign, "SERVICE");
    }

    @Test
    void duplicateMappingsInOneServiceAreDisputedOnlyIfReachable() throws WorkspaceException {
        String id = service("products", "local", "shop", null);
        endpoint(id, "/items/{id}", "GET");
        endpoint(id, "/items/{sku}", "GET");
        String other = endpoint(id, "/items/{sku}", "POST");
        Decision conflict = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals(CONFLICT, conflict.state());
        assertEquals("DUPLICATE_MAPPING", conflict.reason());
        assertEquals(2, conflict.options().stream().filter(item -> item.verdict() == DISPUTED).count());
        assertExcluded(conflict, other, "METHOD");

        endpoints.removeFirst();
        endpoints.removeFirst();
        endpoint(id, "/items/{sku}", "POST");
        Decision missing = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals(UNRESOLVED, missing.state());
        assertEquals("NO_ROUTE", missing.reason());
    }

    @Test
    void aSecondConditionalHandlerAlsoDowngradesAnUnconditionalOne() throws WorkspaceException {
        String id = service("products", "local", "shop", null);
        endpoint(id, "/items/{sku}", "GET", new Condition("HEADER.X-Mode", "=", "detail", true, "header"));
        assertEquals(CANDIDATE, resolve("shop", SERVICE, HTTP_MATCH).state());
        String unconditional = endpoint(id, "/items/{id}", "GET");
        Decision decision = resolve("shop", SERVICE, HTTP_MATCH);
        assertEquals(CANDIDATE, decision.state());
        assertEquals("UNKNOWN_HEADER", decision.reason());
        assertEquals(POSSIBLE, option(decision, unconditional).verdict());
    }

    @Test
    void excludedEndpointsCountAgainstBudgetAndMatchingHonorsInterruption() throws WorkspaceException {
        String id = service("products", "local", "shop", null);
        endpoint(id, "/items/{sku}", "GET");
        endpoint(id, "/other", "GET");
        budget = budget.with(OPTIONS, 1);
        TaskException failure = assertThrows(TaskException.class, () -> resolve("shop", SERVICE, HTTP_MATCH));
        assertEquals(RESOURCE_LIMIT, failure.code());
        budget = TaskBudget.defaults();
        check = () -> {
            if (!results.isEmpty()) {
                throw new IllegalStateException("停止匹配");
            }
        };
        assertThrows(IllegalStateException.class, () -> resolve("shop", SERVICE, HTTP_MATCH));
    }

    private static void assertExcluded(Decision decision, String id, String reason) {
        Option excluded = option(decision, id);
        assertEquals(EXCLUDE, excluded.verdict());
        assertEquals(List.of(reason), excluded.reasons());
    }

    private String endpoint(String serviceId, String path, String method, Condition... conditions)
            throws WorkspaceException {
        Entity entity = Entity.endpoint("handler" + endpoints.size(), SLOT, "controller", serviceId,
                HttpMethods.of(method), List.of(path), List.of(conditions));
        SemanticRecord record = located(entity);
        endpoints.add(record);
        return record.id();
    }

    private static Option option(Decision decision, String target) {
        return decision.options().stream().filter(item -> item.targetId().equals(target)).findFirst().orElseThrow();
    }

    private String service(String repoKey, String environment, String binding, String name) throws WorkspaceException {
        SemanticRecord repo = version.record(new Repository(repoKey, "DIRECTORY", null, null));
        SemanticRecord module = version.record(new SourceModule(repo.id(), "web", List.of("src/main/java")));
        List<SemanticRecord> files = new ArrayList<>();
        if (name != null) {
            String key = "spring.application.name";
            String text = key + "=" + name;
            FileFingerprint.Field field = new FileFingerprint.Field(key, 0, KNOWN, name, 0, text.length());
            FileFingerprint projection = FileFingerprint.project(SourceText.decode(UTF_8.encode(text)), List.of(field));
            files.add(version.record(new SourceFile(repo.id(), module.id(), "application.properties", projection)));
        }
        return ServiceIdentity.contribute(version, repo, module, environment, binding, COMPLETE, files, record -> {
            if (record.fact() instanceof Service) {
                services.add(record);
            }
            records.put(record.id(), record);
        });
    }

    private SemanticRecord located(Entity entity) throws WorkspaceException {
        EvidenceSource source = EvidenceSource.javaSource("file_" + "1".repeat(64), UTF_8.encode("@Mapping"));
        SemanticRecord evidence = version.record(source.evidence(entity.id(version.workspace()), "mapping", 0, 0, 8));
        records.put(evidence.id(), evidence);
        return version.record(entity, Basis.direct(evidence));
    }

    private Decision resolve(String name, AddressKind address, RelationKind kind) throws WorkspaceException {
        results.clear();
        SemanticRecord client = located(Entity.client("client", SLOT, name, address, "other", "/items", List.of()));
        SemanticRecord request = located(Entity.request("read", SLOT, client.id(), name, HttpMethods.of("GET"),
                List.of("/items", "/{id}"), List.of()));
        EndpointCatalog catalog = new EndpointCatalog(endpoints, () -> {}, results::add);
        FeignResolver resolver = new FeignResolver(budget, check, results::add, services,
                catalog, "local", records, incomplete, Set.of());
        resolver.resolve(new FeignSemantics.Request(caller, client, request));
        return results.stream().map(SemanticRecord::fact).filter(Decision.class::isInstance)
                .map(Decision.class::cast).filter(item -> item.predicate() == kind).findFirst().orElseThrow();
    }
}
