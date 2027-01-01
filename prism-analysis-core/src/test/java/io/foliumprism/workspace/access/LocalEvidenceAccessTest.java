package io.foliumprism.workspace.access;

import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.execution.ExecutionResources.Reservation;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.IsolationFixture;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.query.evidence.EvidenceReader;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.model.evidence.enums.SnippetStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 虚构输入使用本机受控文件访问，隔离启动器用独立正对照验证预检与回源的次序
 */
@EnabledIf("hasFileAccess")
class LocalEvidenceAccessTest extends WorkspaceDirectories {

    private static final String CALL = "client.find(id)";
    private static final String OWNER = "occurrence_" + "a".repeat(64);
    private static final String SOURCE = "// upload token-synthetic\r\nclass A { void run() { " + CALL + "; } }";

    private final ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicInteger opened = new AtomicInteger();
    private boolean brokenIsolation;
    private FileAccessProvider provider = FileAccessProvider::current;
    private final WorkerIsolation isolation = IsolationFixture.create((module, check) -> {
        assertEquals(" ", UTF_8.decode(module.slots().getFirst().content()).toString());
        probes.incrementAndGet();
        check.run();
        if (brokenIsolation) {
            throw new IOException("token-synthetic");
        }
    });

    private Path java;
    private InputPlan plan;
    private InputManifest manifest;
    private TaskReceipt receipt;
    private SourceEvidence call;
    private WorkspaceRegistry registry;
    private WorkspaceDiscovery discovery;
    private LocalEvidenceAccess access;

    @BeforeEach
    void prepare() throws Exception {
        java = Files.createDirectories(input.resolve("src/main/java")).resolve("A.java");
        Files.writeString(java, SOURCE);
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        OutputPlan out = OutputPlan.create(directory, directory, output, scratch, Path.of("delivery"));
        discovery = WorkspaceDiscovery.preflight(request, new DiscoveryPolicy(Set.of(input), Set.of()),
                TaskBudget.defaults(), out, resources, IsolationFixture.create((module, check) -> check.run()),
                () -> {}, FileAccessProvider::current, AnalysisPlan.forTask(true));
        plan = discovery.register(registry);
        UUID runId = UUID.randomUUID();
        InputPlan.Analysis analysis = plan.identify((entries, included) -> {}, runId, resources, isolation, () -> {
            opened.incrementAndGet();
            return provider.open();
        });
        manifest = analysis.result().manifest();
        access = analysis.evidenceAccess();
        receipt = new TaskReceipt(runId, null, plan.task(), TaskState.SUCCEEDED, null, null, null, null, null,
                null, List.of(), Map.of(), false, false, null, null, null, List.of());
        call = EvidenceSource.javaSource(manifest.files().getFirst().fileId(), UTF_8.encode(SOURCE))
                .evidence(OWNER, "call", 0, SOURCE.indexOf(CALL), SOURCE.indexOf(CALL) + CALL.length());
    }

    @AfterEach
    void close() {
        resources.close();
        assertEquals(0, resources.inFlight());
    }

    @Test
    void exactOriginalSourceRequiresFreshAdmissionAndIndependentPermissions() {
        EvidenceReader reader = EvidenceReader.local(ignored -> false, ignored -> true, access);
        assertEquals(RESTRICTED, reader.detached(call, plan.task().workspaceId(), true, () -> true).snippetStatus());
        assertNull(reader.read(call, manifest, receipt, false, () -> true).snippetStatus());
        EvidenceReader denied = EvidenceReader.local(ignored -> true, ignored -> false, access);
        assertEquals(RESTRICTED, denied.read(call, manifest, receipt, true, () -> true).snippetStatus());
        assertEquals(0, probes.get());
        assertEquals(0, opened.get());
        for (int index = 1; index <= 2; index++) {
            EvidenceReader.Result result = reader.read(call, manifest, receipt, true, () -> true);
            assertEquals(AVAILABLE, result.snippetStatus());
            assertEquals(CALL, result.data().get("snippet"));
            assertFalse(result.data().containsKey("location"));
            assertFalse(result.data().toString().contains("synthetic"));
            assertFalse(result.toString().contains(CALL));
            assertEquals(index, probes.get());
            assertEquals(index, opened.get());
            assertEquals(0, resources.inFlight());
        }
    }

    private EvidenceReader.Result request() {
        return EvidenceReader.local(ignored -> true, ignored -> true, access)
                .read(call, manifest, receipt, true, () -> true);
    }

    @Test
    void failedIsolationCannotOpenTheFileProviderOrFallBackToInventory() {
        brokenIsolation = true;
        EvidenceReader.Result result = request();
        assertEquals(0, opened.get());
        brokenIsolation = false;
        assertEquals(UNAVAILABLE, result.snippetStatus());
        assertEquals(call.location(), result.data().get("location"));
        assertFalse(result.data().containsKey("snippet"));
        assertFalse(result.data().toString().contains("synthetic"));
        assertEquals(AVAILABLE, request().snippetStatus());
    }

    @Test
    void changedMissingAndLinkedFilesNeverSupplyTheHistoricalText() throws IOException {
        Files.writeString(java, SOURCE.replace("find", "load"));
        EvidenceReader.Result changed = request();
        assertEquals(MISMATCH, changed.snippetStatus());
        assertFalse(changed.data().containsKey("snippet"));
        assertEquals(call.location(), changed.data().get("location"));
        Files.delete(java);
        assertEquals(UNAVAILABLE, request().snippetStatus());
        Path outside = Files.writeString(directory.resolve("token-outside.java"), SOURCE);
        Files.createLink(java, outside);
        EvidenceReader.Result link = request();
        assertEquals(RESTRICTED, link.snippetStatus());
        assertFalse(link.data().containsKey("snippet"));
        assertFalse(link.data().toString().contains("outside"));
    }

    @Test
    void mixedOrReboundInputsCannotReuseTheOriginalRegistration() throws Exception {
        InputPlan.Analysis other = plan.identify((entries, included) -> {}, UUID.randomUUID());
        InputManifest next = other.result().manifest();
        assertEquals(next.inputId(), manifest.inputId());
        assertNull(other.evidenceAccess());
        EvidenceReader reader = EvidenceReader.local(ignored -> true, ignored -> true, access);
        TaskReceipt foreign = new TaskReceipt(UUID.randomUUID(), null, plan.task(), TaskState.SUCCEEDED, null,
                null, null, null, null, null, List.of(), Map.of(), false, false, null, null, null, List.of());
        assertEquals(RESTRICTED, reader.read(call, manifest, foreign, true, () -> true).snippetStatus());
        assertEquals(RESTRICTED, reader.read(call, next, receipt, true, () -> true).snippetStatus());
        assertEquals(RESTRICTED, reader.read(call, null, receipt, true, () -> true).snippetStatus());
        discovery.rebind(registry, plan.task().workspaceId(), plan.repositoryKeys());
        assertEquals(MISMATCH, request().snippetStatus());
        assertEquals(0, probes.get());
        assertEquals(0, opened.get());
    }

    @Test
    void replacingTheFileAfterReadRejectsEvenAnIdenticalCopy() {
        provider = () -> new ForwardingFileAccess() {

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer bytes = super.read(request);
                assertDoesNotThrow(() -> {
                    Files.move(java, directory.resolve("retired.java"));
                    Files.writeString(java, SOURCE);
                });
                return bytes;
            }
        };
        assertEquals(MISMATCH, request().snippetStatus());
    }

    @Test
    void neverOpensConfigurationOrDisplaysCommentText() throws WorkspaceException {
        FileFingerprint.Field field = new FileFingerprint.Field("spring.application.name", 0,
                ProjectionState.KNOWN, "products", 0, 32);
        SourceEvidence config = EvidenceSource.configuration(call.fileId(),
                UTF_8.encode("spring.application.name=products\ntoken=sample"), List.of(field))
                .evidence(OWNER, "CONFIG", 0, 0, 32);
        EvidenceReader reader = EvidenceReader.local(ignored -> true, ignored -> true, access);
        EvidenceReader.Result result = reader.read(config, manifest, receipt, true, () -> true);
        assertEquals(RESTRICTED, result.snippetStatus());
        assertFalse(result.data().toString().contains("sample"));
        assertEquals(0, probes.get());
        SourceEvidence comment = EvidenceSource.javaSource(call.fileId(), UTF_8.encode(SOURCE))
                .evidence(OWNER, "call", 0, 0, SOURCE.indexOf('\r'));
        assertEquals(RESTRICTED, reader.read(comment, manifest, receipt, true, () -> true).snippetStatus());
    }

    @Test
    void revocationAfterReadDiscardsTheSnippetAndCancellationPropagates() {
        AtomicBoolean revoked = new AtomicBoolean();
        provider = () -> new ForwardingFileAccess() {

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer content = super.read(request);
                revoked.set(true);
                return content;
            }
        };
        EvidenceReader reader = EvidenceReader.local(ignored -> true, ignored -> !revoked.get(), access);
        EvidenceReader.Result denied = reader.read(call, manifest, receipt, true, () -> true);
        assertTrue(revoked.get());
        assertEquals(RESTRICTED, denied.snippetStatus());
        assertFalse(denied.data().containsKey("snippet"));
        revoked.set(false);
        QueryException cancelled = assertThrows(QueryException.class, () -> reader.read(call, manifest, receipt,
                true, () -> {
                    if (revoked.get()) {
                        throw new QueryException(QueryStatus.CANCELLED);
                    }
                    return true;
                }));
        assertEquals(QueryStatus.CANCELLED, cancelled.status());
    }

    @Test
    void fieldPolicyCanChangeWhileCheckingTheFinalLocation() {
        AtomicBoolean allow = new AtomicBoolean(true);
        AtomicInteger locations = new AtomicInteger();
        EvidenceReader reader = EvidenceReader.local(ignored -> {
            if (locations.incrementAndGet() > 1) {
                allow.set(false);
            }
            return true;
        }, ignored -> allow.get(), access);
        EvidenceReader.Result result = reader.read(call, manifest, receipt, true, () -> true);
        assertEquals(RESTRICTED, result.snippetStatus());
        assertFalse(result.data().containsKey("snippet"));
    }

    @Test
    void usesHostCapacityAndReturnsTheProcessingPermitAfterFailureAndSuccess() {
        try (Reservation first = resources.reserveAdmission(plan.task().workspaceId());
             Reservation second = resources.reserveAdmission(plan.task().workspaceId())) {
            assertNotNull(first);
            assertNotNull(second);
            assertEquals(UNAVAILABLE, request().snippetStatus());
            assertEquals(0, probes.get());
        }
        try (Reservation competing = resources.reserveAdmission(UUID.randomUUID())) {
            assertTrue(competing.tryAcquireReading(1));
            assertFalse(competing.tryAcquireReading(1));
            assertEquals(UNAVAILABLE, request().snippetStatus());
            assertEquals(1, resources.inFlight());
        }
        assertEquals(AVAILABLE, request().snippetStatus());
        try (Reservation after = resources.reserveAdmission(plan.task().workspaceId())) {
            assertTrue(after.tryAcquireReading(256L * 1024 * 1024));
            assertThrows(IllegalStateException.class, () -> resources.tryAdmit(plan.task().workspaceId(),
                    UUID.randomUUID(), () -> {}, () -> {}, () -> {}, after));
        }
        assertEquals(0, resources.inFlight());
    }
}
