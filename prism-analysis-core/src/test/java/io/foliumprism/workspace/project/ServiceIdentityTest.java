package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.model.*;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.SourceText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.api.task.enums.TaskCode.BINDING_CONFLICT;
import static io.foliumprism.api.task.enums.TaskCode.MISSING_CONFIG;
import static io.foliumprism.api.task.enums.TaskCode.UNKNOWN_SERVICE;
import static io.foliumprism.api.task.enums.TaskStage.PARSE;
import static io.foliumprism.api.task.enums.TaskStage.RESOLVE;
import static io.foliumprism.model.enums.Dimension.LOCATION;
import static io.foliumprism.model.enums.RecordType.CONFIG;
import static io.foliumprism.model.enums.RecordType.SERVICE;
import static io.foliumprism.model.enums.RelationKind.CONFIGURES;
import static io.foliumprism.workspace.enums.ConfigCoverage.COMPLETE;
import static io.foliumprism.workspace.enums.ProjectionState.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ServiceIdentityTest {

    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord workspace = version.record(new Workspace("sample"));
    private final SemanticRecord repo = version.record(new Repository("shops", "DIRECTORY", null, null));
    private final SemanticRecord module = version.record(new SourceModule(repo.id(), "web", List.of("src/main/java")));

    @Test
    void unnamedServiceKeepsItsModuleKeyAndDoesNotGuessTheRepositoryName() {
        SemanticGraph graph = graph("local", null, List.of());
        SemanticRecord service = graph.records(SERVICE).getFirst();
        assertEquals(new Service(repo.id(), "web", List.of(module.id()), List.of(), "local"), service.fact());
        assertEquals(List.of(new ModelDiagnostic(service.id(), UNKNOWN_SERVICE, RESOLVE, 0)), graph.diagnostics());
        assertTrue(graph.sources(service.id()).isEmpty());
    }

    @Test
    void environmentChangesRevisionAndRepositoryChangesIdentity() {
        SemanticRecord local = graph("local", null, List.of()).records(SERVICE).getFirst();
        SemanticRecord other = graph("test", null, List.of()).records(SERVICE).getFirst();
        assertEquals(local.id(), other.id());
        assertNotEquals(local.revision().semanticHash(), other.revision().semanticHash());

        SemanticRecord catalog = version.record(new Repository("catalog", "DIRECTORY", null, null));
        SemanticRecord web = version.record(new SourceModule(catalog.id(), "web", List.of("src/main/java")));
        List<SemanticRecord> records = new ArrayList<>(List.of(workspace, repo, module, catalog, web));
        ServiceIdentity.contribute(version, repo, module, "local", null, COMPLETE, List.of(), records::add);
        ServiceIdentity.contribute(version, catalog, web, "local", null, COMPLETE, List.of(), records::add);
        SemanticGraph combined = SemanticGraph.build(version, records, TaskBudget.defaults(), () -> {});
        assertEquals(2, combined.records(SERVICE).size());
        assertEquals(2, combined.diagnosticCounts().get(UNKNOWN_SERVICE));
    }

    @Test
    void manualBindingKeepsCaseAndGroundsBothConfigurationAndService() {
        SemanticGraph graph = graph("local", "Shop-API", List.of());
        SemanticRecord service = graph.records(SERVICE).getFirst();
        assertEquals(List.of("Shop-API"), ((Service) service.fact()).names());
        assertTrue(graph.diagnostics().isEmpty());
        SemanticRecord config = graph.records(CONFIG).getFirst();
        assertEquals(Configuration.binding(service.id(), "shops", "Shop-API"), config.fact());
        SemanticRecord source = graph.evidenceFor(service.id()).getFirst();
        SourceEvidence manual = (SourceEvidence) source.fact();
        assertEquals(EvidenceOrigin.MANUAL, manual.origin());
        assertNull(manual.fileId());
        assertNull(manual.range());
        assertEquals("shops", manual.location().get("repo_key"));
        assertEquals("Shop-API", manual.location().get("service_name"));
        assertEquals(List.of(source), graph.sources(service.id()));
        assertEquals(List.of(source), graph.sources(config.id()));
        Relation edge = Relation.structure(CONFIGURES, config.id(), service.id(), config.id());
        assertEquals(List.of(edge), graph.incoming(service.id(), CONFIGURES));
        assertEquals(List.of(edge), graph.outgoing(config.id(), CONFIGURES));
        assertEquals(List.of(source), graph.sources(edge.id(version.workspace())));

        SemanticRecord renamed = graph("local", "shop-api", List.of()).records(SERVICE).getFirst();
        assertEquals(service.id(), renamed.id());
        assertNotEquals(service.revision().semanticHash(), renamed.revision().semanticHash());
        assertNotEquals(service.revision().basisHash(), renamed.revision().basisHash());
    }

    @Test
    void manualBindingRejectsUnapprovedValuesAndMismatchedInputs() {
        assertThrows(IllegalArgumentException.class, () -> graph("local", "${service}", List.of()));
        SemanticRecord catalog = version.record(new Repository("catalog", "DIRECTORY", null, null));
        List<SemanticRecord> records = new ArrayList<>();
        assertThrows(IllegalArgumentException.class, () ->
                ServiceIdentity.contribute(version, catalog, module, "local", "Shop", COMPLETE, List.of(), records::add));
        ModelVersion other = new ModelVersion(version.workspace(), "1".repeat(64));
        assertThrows(IllegalArgumentException.class, () ->
                ServiceIdentity.contribute(other, repo, module, "local", "Shop", COMPLETE, List.of(), records::add));
        assertTrue(records.isEmpty());
    }

    @Test
    void conflictingSelectionsForTheSameRepositoryCannotShareAGraph() {
        List<SemanticRecord> records = new ArrayList<>(List.of(workspace, repo, module));
        ServiceIdentity.contribute(version, repo, module, "local", "Shop", COMPLETE, List.of(), records::add);
        ServiceIdentity.contribute(version, repo, module, "local", "Store", COMPLETE, List.of(), records::add);
        assertThrows(IllegalArgumentException.class, () ->
                SemanticGraph.build(version, records, TaskBudget.defaults(), () -> {}));
    }

    @Test
    void projectionUsesOnlyApprovedValuesAndRetainsTheirOriginalRange() throws WorkspaceException {
        SourceText text = SourceText.decode(UTF_8.encode("private=token\r\nspring.application.name=Shop"));
        List<Field> fields = new ArrayList<>(List.of(new Field("spring.application.name", 0, KNOWN, "Shop", 15, 43)));
        SemanticRecord file = file("app.properties", FileFingerprint.project(text, fields));
        fields.clear();

        SemanticGraph graph = graph("local", null, List.of(file));
        SemanticRecord service = graph.records(SERVICE).getFirst();
        assertEquals(List.of("Shop"), ((Service) service.fact()).names());
        assertTrue(graph.diagnostics().isEmpty());
        SemanticRecord config = graph.records(CONFIG).getFirst();
        assertEquals(new Configuration(service.id(), file.id(), 0, KNOWN, "Shop", List.of()), config.fact());
        assertEquals(List.of(Relation.structure(CONFIGURES, config.id(), service.id(), config.id())),
                graph.incoming(service.id(), CONFIGURES));
        assertEquals(graph.sources(config.id()), graph.sources(service.id()));
        SourceEvidence evidence = (SourceEvidence) graph.sources(service.id()).getFirst().fact();
        assertEquals(EvidenceOrigin.CONFIG, evidence.origin());
        assertEquals(file.id(), evidence.fileId());
        assertEquals(config.id(), evidence.ownerId());
        assertEquals(new SourceText.Range(15, 43, 2, 2), evidence.range());
        assertFalse(evidence.location().toString().contains("token"));
    }

    @Test
    void projectionAndOverrideKeepBothSourcesAndRevertWithoutChangingIdentity() throws WorkspaceException {
        SemanticRecord file = projected("app.yml", KNOWN, "Shop");
        SemanticGraph selected = graph("local", "Store", List.of(file));
        SemanticRecord service = selected.records(SERVICE).getFirst();
        assertEquals(List.of("Store"), ((Service) service.fact()).names());
        assertEquals(2, selected.incoming(service.id(), CONFIGURES).size());
        assertEquals(2, selected.sources(service.id()).size());
        Configuration manual = selected.records(CONFIG).stream().map(row -> (Configuration) row.fact())
                .filter(item -> item.bindingRepoKey() != null).findFirst().orElseThrow();
        SemanticGraph reverted = graph("local", null, List.of(file));
        SemanticRecord automatic = reverted.records(CONFIG).getFirst();
        assertEquals(List.of(automatic.id()), manual.overriddenIds());
        assertEquals(automatic.revision(), selected.get(automatic.id()).revision());
        assertEquals(List.of("Shop"), ((Service) reverted.get(service.id()).fact()).names());
        assertEquals(1, reverted.sources(service.id()).size());
        assertEquals(1, reverted.records(CONFIG).size());
    }

    @Test
    void projectionRequiresAgreementAcrossFilesAndRejectsEvenIdenticalDuplicateKeys() throws WorkspaceException {
        SemanticRecord primary = projected("app.yml", KNOWN, "Shop");
        SemanticRecord same = projected("other.yml", KNOWN, "Shop");
        SemanticGraph agreed = graph("local", null, List.of(primary, same));
        SemanticRecord service = agreed.records(SERVICE).getFirst();
        assertEquals(List.of("Shop"), ((Service) service.fact()).names());
        assertEquals(2, agreed.sources(service.id()).size());

        SemanticRecord different = projected("other.yml", KNOWN, "shop");
        SemanticGraph conflict = graph("local", null, List.of(primary, different));
        SemanticGraph reversed = graph("local", null, List.of(different, primary));
        assertEquals(conflict.get(service.id()).revision(), reversed.get(service.id()).revision());
        assertTrue(((Service) conflict.get(service.id()).fact()).names().isEmpty());
        assertEquals(1, conflict.diagnosticCounts().get(BINDING_CONFLICT));
        assertEquals(1, conflict.diagnosticCounts().get(UNKNOWN_SERVICE));
        assertEquals(2, conflict.sources(service.id()).size());

        SemanticRecord duplicate = file("app.properties", duplicateNames());
        SemanticGraph repeated = graph("local", null, List.of(duplicate));
        assertTrue(((Service) repeated.get(service.id()).fact()).names().isEmpty());
        assertEquals(1, repeated.diagnosticCounts().get(BINDING_CONFLICT));
        assertEquals(2, repeated.records(CONFIG).size());
        assertEquals(2, repeated.sources(service.id()).size());
        for (SemanticRecord owner : repeated.records(CONFIG)) {
            Configuration config = (Configuration) owner.fact();
            List<SemanticRecord> sources = repeated.sources(owner.id());
            assertEquals(1, sources.size());
            SourceEvidence evidence = (SourceEvidence) sources.getFirst().fact();
            assertEquals(owner.id(), evidence.ownerId());
            assertEquals("name", evidence.role());
            assertEquals(0, evidence.ordinal());
            assertEquals(config.ordinal() == 0 ? new SourceText.Range(0, 28, 1, 1)
                    : new SourceText.Range(29, 57, 2, 2), evidence.range());
        }
    }

    private FileFingerprint duplicateNames() throws WorkspaceException {
        String line = "spring.application.name=Shop";
        SourceText text = SourceText.decode(UTF_8.encode(line + "\n" + line));
        return FileFingerprint.project(text, List.of(
                new Field("spring.application.name", 0, KNOWN, "Shop", 0, 28),
                new Field("spring.application.name", 1, KNOWN, "Shop", 29, 57)));
    }

    @Test
    void multipleFieldsForTheSameOwnerAndRoleKeepDistinctEvidenceKeys() throws WorkspaceException {
        FileFingerprint fingerprint = duplicateNames();
        String fileId = file("app.properties", fingerprint).id();
        SourceEvidence first = EvidenceSource.projected(fileId, fingerprint, module.id(), "name", 0);
        SourceEvidence second = EvidenceSource.projected(fileId, fingerprint, module.id(), "name", 1);
        assertNotEquals(first.key(), second.key());
        assertEquals(1, second.ordinal());
        assertEquals(new SourceText.Range(29, 57, 2, 2), second.range());
    }

    @Test
    void projectionStateBlocksSelectionWithoutSuppressingManualEvidence() throws WorkspaceException {
        SemanticRecord known = projected("app.yml", KNOWN, "Shop");
        for (ProjectionState state : List.of(UNKNOWN, RESTRICTED, CONFLICT)) {
            SemanticRecord blocked = projected("other.yml", state, null);
            SemanticGraph graph = graph("local", null, List.of(blocked, known));
            SemanticRecord service = graph.records(SERVICE).getFirst();
            assertTrue(((Service) service.fact()).names().isEmpty());
            assertEquals(1, graph.diagnosticCounts().get(UNKNOWN_SERVICE));
            assertEquals(state == CONFLICT, graph.diagnosticCounts().containsKey(BINDING_CONFLICT));
            assertEquals(2, graph.sources(service.id()).size());
            assertTrue(graph.records(CONFIG).stream().map(row -> (Configuration) row.fact())
                    .anyMatch(config -> config.state() == state && !config.data().containsKey("public_value")));

            SemanticGraph manual = graph("local", "Store", List.of(blocked, known));
            assertEquals(List.of("Store"), ((Service) manual.get(service.id()).fact()).names());
            assertFalse(manual.diagnosticCounts().containsKey(UNKNOWN_SERVICE));
            assertEquals(3, manual.sources(service.id()).size());
        }
    }

    @Test
    void projectionDistinguishesUnavailableFromAnApprovedEmptySelection() throws WorkspaceException {
        SemanticRecord empty = file("other.yml", FileFingerprint.project(SourceText.decode(UTF_8.encode("")), List.of()));
        SemanticRecord unavailable = file("other.yml", FileFingerprint.unavailable());
        SemanticGraph noValue = graph("local", null, List.of(empty));
        SemanticGraph noAccess = graph("local", null, List.of(unavailable));
        SemanticRecord missing = noAccess.records(SERVICE).getFirst();
        SemanticRecord absent = noValue.get(missing.id());
        assertEquals(absent.revision().semanticHash(), missing.revision().semanticHash());
        assertNotEquals(absent.revision().basisHash(), missing.revision().basisHash());
        assertEquals(List.of(missing), noAccess.dependents(unavailable.id(), LOCATION));
        assertEquals(List.of(absent), noValue.dependents(empty.id(), LOCATION));
        assertTrue(noAccess.sources(missing.id()).isEmpty());
        assertTrue(noValue.sources(absent.id()).isEmpty());

        SemanticRecord known = projected("app.yml", KNOWN, "Shop");
        SemanticGraph available = graph("local", null, List.of(known, empty));
        assertEquals(List.of("Shop"), ((Service) available.records(SERVICE).getFirst().fact()).names());
        assertTrue(available.diagnostics().isEmpty());

        SemanticGraph blocked = graph("local", null, List.of(known, unavailable));
        assertTrue(((Service) blocked.records(SERVICE).getFirst().fact()).names().isEmpty());
        assertTrue(blocked.diagnostics().contains(new ModelDiagnostic(unavailable.id(), MISSING_CONFIG, RESOLVE, 0)));
        assertEquals(1, blocked.diagnosticCounts().get(UNKNOWN_SERVICE));
        assertEquals(1, blocked.records(CONFIG).size());
        SemanticGraph manual = graph("local", "Store", List.of(unavailable));
        assertEquals(List.of("Store"), ((Service) manual.records(SERVICE).getFirst().fact()).names());
        assertEquals(1, manual.diagnosticCounts().get(MISSING_CONFIG));
        assertFalse(manual.diagnosticCounts().containsKey(UNKNOWN_SERVICE));
    }

    @ParameterizedTest
    @CsvSource({"OVERLAY, UNRESOLVED_REFERENCE", "INVALID, SYNTAX_ERROR", "LIMIT, FILE_LIMIT",
            "DUPLICATE, BINDING_CONFLICT", "UNSUPPORTED, UNRESOLVED_REFERENCE", "UNSAFE, SYNTAX_ERROR"})
    void rejectedFilesBlockAutomaticSelectionButKeepExplicitChoicesAndTheirCauses(ConfigIssue issue, TaskCode expected)
            throws WorkspaceException {
        SemanticRecord known = projected("app.yml", KNOWN, "Shop");
        SemanticRecord rejected = file("other.yaml", FileFingerprint.unavailable(issue));
        SemanticGraph manual = graph("local", "Store", List.of(known, rejected));
        SemanticGraph automatic = graph("local", null, List.of(rejected, known));
        String id = manual.records(SERVICE).getFirst().id();
        assertEquals(List.of("Store"), ((Service) manual.get(id).fact()).names());
        assertTrue(((Service) automatic.get(id).fact()).names().isEmpty());
        assertEquals(1, automatic.diagnosticCounts().get(UNKNOWN_SERVICE));
        assertFalse(automatic.diagnosticCounts().containsKey(MISSING_CONFIG));
        for (SemanticGraph result : List.of(manual, automatic)) {
            assertTrue(result.diagnostics().contains(new ModelDiagnostic(rejected.id(), expected, PARSE, 0)));
        }
    }

    @ParameterizedTest
    @CsvSource({"REFERENCE, MISSING_CONFIG, ${name}", "DEFAULT, UNRESOLVED_REFERENCE, ${name:store}",
            "NESTED, UNRESOLVED_REFERENCE, ${name:${other}}", "DYNAMIC, UNRESOLVED_REFERENCE, #{name}",
            "EMPTY, MISSING_CONFIG, ''", "PRIVATE, UNRESOLVED_REFERENCE, synthetic_secret",
            "UNSUPPORTED, UNRESOLVED_REFERENCE, two words"})
    void unresolvedFieldsKeepTheirOwnDiagnosticAndEvidenceEvenAfterOverride(ConfigIssue issue, TaskCode expected,
            String value) throws WorkspaceException {
        ProjectionState state = issue == ConfigIssue.PRIVATE ? RESTRICTED : UNKNOWN;
        String raw = "spring.application.name: " + value;
        Field field = new Field("spring.application.name", 0, state, null, 0, raw.length());
        FileFingerprint fingerprint = FileFingerprint.project(SourceText.decode(UTF_8.encode(raw)), List.of(field), issue);
        SemanticRecord projected = file("app.yml", fingerprint);
        SemanticGraph automatic = graph("local", null, List.of(projected));
        SemanticGraph manual = graph("local", "Store", List.of(projected));
        SemanticRecord declaration = automatic.records(CONFIG).getFirst();
        assertFalse(declaration.fact().data().containsKey("public_value"));
        for (SemanticGraph result : List.of(automatic, manual)) {
            assertTrue(result.diagnostics().contains(new ModelDiagnostic(declaration.id(), expected, PARSE, 0)));
            assertEquals(1, result.sources(declaration.id()).size());
            assertEquals(declaration.revision(), result.get(declaration.id()).revision());
            assertEquals(declaration.fact(), result.get(declaration.id()).fact());
        }
        assertEquals(1, automatic.diagnosticCounts().get(UNKNOWN_SERVICE));
        assertFalse(manual.diagnosticCounts().containsKey(UNKNOWN_SERVICE));
    }

    @Test
    void projectionRejectsForeignOrUnapprovedInputBeforeContributingEvidence() throws WorkspaceException {
        SemanticRecord local = projected("app.yml", KNOWN, "Shop");
        FileFingerprint fingerprint = ((SourceFile) local.fact()).fingerprint();
        assertThrows(UnsupportedOperationException.class, () -> fingerprint.fields().clear());
        assertThrows(IllegalArgumentException.class, () ->
                EvidenceSource.projected(local.id(), fingerprint, module.id(), "name", 1));
        assertThrows(IllegalArgumentException.class, () ->
                EvidenceSource.projected(local.id(), FileFingerprint.unavailable(), module.id(), "name", 0));

        ModelVersion other = new ModelVersion(version.workspace(), "1".repeat(64));
        SemanticRecord foreign = version.record(new SourceModule(repo.id(), "client", List.of("src")));
        List<SemanticRecord> records = new ArrayList<>();
        for (SemanticRecord invalid : List.of(other.record(local.fact()),
                version.record(new SourceFile(repo.id(), foreign.id(), "app.yml", fingerprint)),
                file("App.java", FileFingerprint.javaSource(UTF_8.encode("class App {}"))))) {
            assertThrows(IllegalArgumentException.class, () ->
                    ServiceIdentity.contribute(version, repo, module, "local", null, COMPLETE, List.of(invalid), records::add));
        }
        assertTrue(records.isEmpty());
    }

    private SemanticRecord file(String path, FileFingerprint fingerprint) {
        return version.record(new SourceFile(repo.id(), module.id(), path, fingerprint));
    }

    private SemanticRecord projected(String path, ProjectionState state, String name) throws WorkspaceException {
        String value = name == null ? "private" : name;
        String content = "spring.application.name: " + value;
        Field field = new Field("spring.application.name", 0, state, name, 0, content.length());
        return file(path, FileFingerprint.project(SourceText.decode(UTF_8.encode(content)), List.of(field)));
    }

    private SemanticGraph graph(String environment, String binding, List<SemanticRecord> configs) {
        List<SemanticRecord> records = new ArrayList<>(List.of(workspace, repo, module));
        records.addAll(configs);
        ServiceIdentity.contribute(version, repo, module, environment, binding, COMPLETE, configs, records::add);
        return SemanticGraph.build(version, records, TaskBudget.defaults(), () -> {});
    }
}
