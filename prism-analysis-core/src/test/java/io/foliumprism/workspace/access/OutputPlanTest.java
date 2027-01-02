package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.OutputPlan.Owner;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceRegistry.Binding;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.enums.OutputNaming;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 只在虚构目录预检产物位置，不分配实际运行号或安装产物
 */
@Timeout(10)
class OutputPlanTest extends WorkspaceDirectories {

    private static final LocalDateTime START = LocalDateTime.of(2027, 1, 2, 3, 4, 5, 6789);
    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000000");
    private static final UUID RUN = UUID.fromString("ffffffff-ffff-4fff-bfff-ffffffffffff");

    @Test
    @EnabledIf("hasFileAccess")
    void failedDirectoryCheckDoesNotBindTheFirstAlias() throws Exception {
        SecureFileAccess files = FileAccessProvider.current();
        Binding binding = register(new WorkspaceRegistry(UUID.randomUUID(), output), WORKSPACE, files);
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        Path outputs = privateDirectory(privateDirectory(directory.resolve(".foliumprism")).resolve("outputs"));
        privateDirectory(outputs.resolve("unknown_9j2abdrls0"));
        assertThrows(WorkspaceException.class, () -> plan.reserve(files, binding, RUN, START, "unknown"));
        assertEquals(outputs.resolve("orders_9j2abdrls0"),
                plan.reserve(files, binding, RUN, START, "orders").getParent());
    }

    @Test
    void usesLocalStartAndUnsignedBase36SuffixesByDefault() throws WorkspaceException {
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        Path expected = directory.resolve(".foliumprism/outputs/workspace_9j2abdrls0/2027-01-02_03-04-05_tjbwk8bt33");
        assertEquals(expected, plan.resolve(WORKSPACE, RUN, START, "workspace", (path, owner) -> null));
        assertFalse(Files.exists(directory.resolve(".foliumprism")));
    }

    @Test
    void lengthensOnlyTheCollidingLevelAndNeverOverwritesARun() throws WorkspaceException {
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        Path outputs = directory.resolve(".foliumprism/outputs");
        Path parent = outputs.resolve("orders_0000000001d7tmz9j2abdrls0");
        Map<Path, Owner> occupants = new HashMap<>();
        // 两个对照标识与原标识分别相差 25 × 36 的 20 次方，末 20 位相同
        Owner other = new Owner(UUID.fromString("0000107a-099c-4604-9dab-390000000000"), null);
        for (String suffix : List.of("9j2abdrls0", "mz9j2abdrls0", "1d7tmz9j2abdrls0", "00001d7tmz9j2abdrls0")) {
            occupants.put(outputs.resolve("orders_" + suffix), other);
        }
        String prefix = "2027-01-02_03-04-05_";
        Owner collision = new Owner(WORKSPACE, UUID.fromString("ffffef85-f663-49fb-a254-c6ffffffffff"));
        for (String suffix : List.of("tjbwk8bt33", "u4tjbwk8bt33", "lwcdu4tjbwk8bt33", "1zz5lwcdu4tjbwk8bt33")) {
            occupants.put(parent.resolve(prefix + suffix), collision);
        }
        Path expected = parent.resolve(prefix + "f5lxx1zz5lwcdu4tjbwk8bt33");
        List<Integer> lengths = new ArrayList<>();
        assertEquals(expected, plan.resolve(WORKSPACE, RUN, START, "orders", (path, owner) -> {
            String name = path.getFileName().toString();
            lengths.add(name.length() - name.lastIndexOf('_') - 1);
            return occupants.putIfAbsent(path, owner);
        }));
        assertEquals(List.of(10, 12, 16, 20, 25, 10, 12, 16, 20, 25), lengths);
        assertEquals(new Owner(WORKSPACE, RUN), occupants.get(expected));
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class,
                () -> plan.resolve(WORKSPACE, RUN, START, "orders", occupants::putIfAbsent)).reason());
        assertEquals(parent.resolve("2027-01-02_03-04-06_tjbwk8bt33"),
                plan.resolve(WORKSPACE, RUN, START.plusSeconds(1), "orders", occupants::putIfAbsent));
        assertEquals(11, occupants.size());
    }

    @Test
    void rejectsUnsafeLabelsIdsAndOversizedNamesBeforeClaim() throws WorkspaceException {
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        OutputPlan.Reservation unused = (path, owner) -> fail("非法参数不应申请名称");
        for (String alias : List.of("", ".", "..", "x/..", "a\\b", "a:b", "nul", "CoM1.txt", "x.",
                "x ", "x\n", "token", "x".repeat(49))) {
            assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                    () -> plan.resolve(WORKSPACE, RUN, START, alias, unused)).reason());
        }
        for (UUID invalid : List.of(new UUID(0, 0), UUID.fromString("12345678-1234-4234-1234-123456789012"))) {
            assertThrows(WorkspaceException.class, () -> plan.resolve(invalid, RUN, START, "demo", unused));
            assertThrows(WorkspaceException.class, () -> plan.resolve(WORKSPACE, invalid, START, "demo", unused));
        }
        assertThrows(WorkspaceException.class, () -> plan.resolve(WORKSPACE, RUN, LocalDateTime.MAX, "demo", unused));
        Path huge = directory.resolve("a".repeat(120)).resolve("b".repeat(120));
        assertEquals(INVALID_PATH, assertThrows(WorkspaceException.class,
                () -> OutputPlan.create(input, huge, output, scratch, null)
                        .resolve(WORKSPACE, RUN, START, "demo", unused)).reason());
        assertThrows(WorkspaceException.class,
                () -> OutputPlan.create(input, null, output, scratch, directory.resolve("NUL.txt")));
    }

    @Test
    void rejectsUnrelatedOrMalformedOwnershipAndOccupiedExplicitOutput() throws WorkspaceException {
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        for (Owner unrelated : List.of(new Owner(WORKSPACE, RUN), new Owner(RUN, null), new Owner(null, null))) {
            assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                    () -> plan.resolve(WORKSPACE, RUN, START, "demo", (path, owner) -> unrelated)).reason());
        }
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> plan.resolve(WORKSPACE, RUN, START, "demo",
                        (path, owner) -> owner.runId() == null ? owner : new Owner(RUN, RUN))).reason());
        OutputPlan explicit = OutputPlan.create(input, null, output, scratch, output.resolve("result"));
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class,
                () -> explicit.resolve(WORKSPACE, RUN, null, null, (path, owner) -> owner)).reason());
    }

    @Test
    void selectsOnlySupportedConfigurationValues() {
        assertEquals(OutputNaming.READABLE, OutputNaming.from(null));
        assertEquals(OutputNaming.READABLE, OutputNaming.from("readable"));
        assertEquals(OutputNaming.UUID, OutputNaming.from("uuid"));
        assertThrows(IllegalArgumentException.class, () -> OutputNaming.from("UUID"));
    }

    private Binding register(WorkspaceRegistry registry, UUID id, SecureFileAccess files) throws WorkspaceException {
        Repository repository = new Repository(input, "orders", "app", Path.of("java"), List.of(), false);
        WorkspaceDescription request = new WorkspaceDescription(id, "demo", "main", "local",
                List.of(repository), Map.of(), 0);
        return registry.register(request, List.of(new Source(repository, WorkspaceAccess.root(files, input, false),
                List.of())));
    }

    @Test
    @EnabledIf("hasFileAccess")
    void concurrentShortIdCollisionHasOneWinnerAndOneExtendedReservation() throws Exception {
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        Binding binding = register(registry, WORKSPACE, files);
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        UUID collision = UUID.fromString("ffffffff-ffff-4fff-bff3-02be46efffff");
        CyclicBarrier ready = new CyclicBarrier(2);
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Path> left = callers.submit(() -> {
                ready.await(5, TimeUnit.SECONDS);
                return plan.reserve(files, binding, RUN, START, "orders");
            });
            Future<Path> right = callers.submit(() -> {
                ready.await(5, TimeUnit.SECONDS);
                return plan.reserve(files, binding, collision, START, "products");
            });
            Path first = left.get(5, TimeUnit.SECONDS);
            Path second = right.get(5, TimeUnit.SECONDS);
            assertEquals(first.getParent(), second.getParent());
            assertEquals(Set.of(30, 32), Set.of(first.getFileName().toString().length(),
                    second.getFileName().toString().length()));
        }
        assertFalse(Files.exists(directory.resolve(".foliumprism")));
    }

    @Test
    @EnabledIf("hasFileAccess")
    void explicitAndUuidModesLeaveAliasUnassignedAndKeepTheSameBinding() throws WorkspaceException {
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        Binding binding = register(registry, WORKSPACE, files);
        OutputPlan explicit = OutputPlan.create(input, null, output, scratch, directory.resolve("result"));
        assertEquals(directory.resolve("result"), explicit.reserve(files, binding, RUN, null, "unused"));
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class,
                () -> explicit.reserve(files, binding, UUID.randomUUID(), START, null)).reason());
        OutputPlan uuid = OutputPlan.create(input, directory, output, scratch, null, OutputNaming.UUID);
        assertEquals(directory.resolve(".foliumprism/outputs/" + WORKSPACE + "/" + RUN),
                uuid.reserve(files, binding, RUN, null, "unused"));
        assertEquals("orders", binding.outputAlias("orders"));
        assertEquals(WORKSPACE, binding.description().workspaceId());
        assertEquals(DENIED, assertThrows(WorkspaceException.class,
                () -> OutputPlan.create(input, directory, directory.resolve("another"), scratch, null)
                        .reserve(files, binding, RUN, START, null)).reason());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void invalidRunCannotFixAnAliasForTheNextRequest() throws WorkspaceException {
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        Binding binding = register(registry, WORKSPACE, files);
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, binding, new UUID(0, 0), START, "invalid")).reason());
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, binding, RUN, null, "invalid")).reason());
        assertEquals("orders_9j2abdrls0", plan.reserve(files, binding, RUN, START, "orders")
                .getParent().getFileName().toString());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void reservesBothNamesAcrossBindingsAndVerifiesPhysicalOwnershipBeforeReuse() throws IOException {
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        Binding first = register(registry, WORKSPACE, files);
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        Path path = plan.reserve(files, first, RUN, START, null);
        assertEquals(directory.resolve(".foliumprism/outputs/demo_9j2abdrls0/2027-01-02_03-04-05_tjbwk8bt33"), path);
        assertFalse(Files.exists(directory.resolve(".foliumprism")));
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, first, RUN, START, "changed")).reason());
        Binding other = register(registry, UUID.fromString("00000000-0000-4000-800c-fd41b9100000"), files);
        assertEquals("demo_n09j2abdrls0",
                plan.reserve(files, other, RUN, START, null).getParent().getFileName().toString());
        Path parent = path.getParent();
        privateDirectory(privateDirectory(directory.resolve(".foliumprism")).resolve("outputs"));
        privateDirectory(parent);
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, first, RUN, START, null)).reason());
        first.confirmOutput(WorkspaceAccess.root(files, parent, true), null);
        privateDirectory(path);
        first.confirmOutput(WorkspaceAccess.root(files, path, true), RUN);
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, first, RUN, START, null)).reason());
        UUID collision = UUID.fromString("ffffffff-ffff-4fff-bff3-02be46efffff");
        Path second = plan.reserve(files, first, collision, START, null);
        assertEquals(parent, second.getParent());
        assertEquals("2027-01-02_03-04-05_u3tjbwk8bt33", second.getFileName().toString());
        assertFalse(Files.exists(second));
        Files.move(parent, parent.resolveSibling("old"));
        privateDirectory(parent);
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, first, UUID.randomUUID(), START, null)).reason());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void rejectsLinksAtBothDerivedLevelsAndUnregisteredDirectories() throws IOException {
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        Binding binding = register(registry, WORKSPACE, files);
        OutputPlan plan = OutputPlan.create(input, directory, output, scratch, null);
        Path path = plan.reserve(files, binding, RUN, START, null);
        Path parent = path.getParent();
        privateDirectory(privateDirectory(directory.resolve(".foliumprism")).resolve("outputs"));
        Files.createSymbolicLink(parent, input);
        assertThrows(WorkspaceException.class, () -> plan.reserve(files, binding, RUN, START, null));
        Files.delete(parent);
        privateDirectory(parent);
        Binding unknown = register(new WorkspaceRegistry(UUID.randomUUID(), output), WORKSPACE, files);
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> plan.reserve(files, unknown, RUN, START, null)).reason());
        binding.confirmOutput(WorkspaceAccess.root(files, parent, true), null);
        Files.createSymbolicLink(path, input);
        assertThrows(WorkspaceException.class, () -> plan.reserve(files, binding, RUN, START, null));
        assertArrayEquals(new String[0], input.toFile().list());
    }

    @Test
    void resolvesEachRunUnderHomeAndUsesExplicitDestinationAsIs() throws WorkspaceException {
        Path home = directory.resolve("home");
        Path state = directory.resolve("state");
        UUID workspace = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        OutputPlan defaults = OutputPlan.create(input, home, state, scratch, null, OutputNaming.UUID);
        Path path = defaults.resolve(workspace, run, START, null, (candidate, owner) -> null);
        assertEquals(home.resolve(".foliumprism/outputs/" + workspace + "/" + run), path);
        assertNotEquals(path, defaults.resolve(workspace, UUID.randomUUID(), START, null, (candidate, owner) -> null));
        Path result = directory.resolve("Order Results");
        for (Path custom : new Path[]{Path.of("../Order Results"), result}) {
            OutputPlan explicit = OutputPlan.create(input, home, state, scratch, custom);
            assertEquals(result, explicit.resolve(workspace, run, START, null, (candidate, owner) -> null));
        }
    }

    @Test
    void rejectsMalformedArgumentsAndDoesNotNormalizeAwayAnUncheckedComponent() {
        for (Path out : new Path[]{Path.of(""), Path.of("  "), Path.of("alias/../result")}) {
            assertThrows(WorkspaceException.class, () -> OutputPlan.create(input, directory, output, scratch, out));
        }
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                () -> OutputPlan.create(Path.of("."), directory, output, scratch, null)).reason());
        assertThrows(WorkspaceException.class, () -> OutputPlan.create(input, null, output, scratch, null));
        assertThrows(WorkspaceException.class, () -> OutputPlan.create(input, directory, Path.of("state"), scratch, null));
        assertThrows(WorkspaceException.class, () -> OutputPlan.create(input, directory, output, null, null));
    }

    @Test
    @EnabledIf("hasFileAccess")
    void acceptsMissingDefaultParentsWithoutCreatingOrChangingAnything() throws IOException {
        Path home = privateDirectory(directory.resolve("home"));
        Path state = home.resolve("data/state");
        OutputPlan plan = OutputPlan.create(directory, home, state, scratch, null);
        preflight(plan);
        assertArrayEquals(new String[0], home.toFile().list());
        Path folium = privateDirectory(home.resolve(".foliumprism"));
        preflight(plan);
        assertArrayEquals(new String[0], folium.toFile().list());
        Path outputs = privateDirectory(folium.resolve("outputs"));
        preflight(plan);
        assertArrayEquals(new String[0], outputs.toFile().list());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void explicitOutputNeedsAnExistingParentAndAVacantNameAndIgnoresTheDefaultHome() throws IOException {
        Path home = directory.resolve("missing");
        Path result = output.resolve("Order Results");
        Path state = directory.resolve("state");
        OutputPlan plan = OutputPlan.create(directory, home, state, scratch, Path.of("./output/Order Results"));
        preflight(plan);
        assertFalse(Files.exists(result));
        assertFalse(Files.exists(home));
        OutputPlan missing = OutputPlan.create(directory, home, state, scratch, home.resolve("result"));
        assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class, () -> preflight(missing)).reason());

        Files.createDirectory(result);
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
        Files.delete(result);
        Files.writeString(result, "preserve");
        assertEquals(OUTPUT_EXISTS, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
        assertEquals("preserve", Files.readString(result));
    }

    @Test
    @EnabledIf("hasFileAccess")
    void rejectsOutputAtAnyInputOrPrivateRootEvenWhenThePathsAreStillMissing() throws IOException {
        Path second = Files.createDirectory(directory.resolve("second"));
        Path state = directory.resolve("state");
        SecureFileAccess files = FileAccessProvider.current();
        List<WorkspaceAccess.Root> inputs = List.of(WorkspaceAccess.root(files, input, false),
                WorkspaceAccess.root(files, second, false));
        for (Path out : new Path[]{input, directory, second.resolve("result"), input.resolve("src/result"),
                directory.resolve("INPUT/result"), state, directory.resolve("STATE/new"), scratch.resolve("new")}) {
            OutputPlan plan = OutputPlan.create(directory, output, state, scratch, out);
            assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class,
                    () -> plan.preflight(files, inputs)).reason(), out.toString());
        }
        OutputPlan homeInside = OutputPlan.create(directory, second, state, scratch, null);
        assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class,
                () -> homeInside.preflight(files, inputs)).reason());
        OutputPlan enclosing = OutputPlan.create(directory, output, state.resolve("nested"), scratch, state);
        assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class, () -> preflight(enclosing)).reason());
        assertFalse(Files.exists(state));
    }

    @Test
    @EnabledIf("hasFileAccess")
    void rejectsLinksAtExistingAndFutureRootsAndNeverFallsBack() throws IOException {
        Path alias = Files.createSymbolicLink(directory.resolve("alias"), input);
        Path state = directory.resolve("state");
        Path home = privateDirectory(directory.resolve("home"));
        for (OutputPlan plan : List.of(
                OutputPlan.create(directory, home, alias.resolve("state"), scratch, null),
                OutputPlan.create(directory, home, state, alias, null),
                OutputPlan.create(directory, home, state, scratch, alias),
                OutputPlan.create(directory, home, state, scratch, alias.resolve("result")))) {
            WorkspaceException error = assertThrows(WorkspaceException.class, () -> preflight(plan));
            assertNotEquals(OUTPUT_EXISTS, error.reason());
        }
        assertArrayEquals(new String[0], home.toFile().list());
        Files.createSymbolicLink(home.resolve(".foliumprism"), output);
        OutputPlan defaults = OutputPlan.create(directory, home, state, scratch, null);
        assertThrows(WorkspaceException.class, () -> preflight(defaults));
        assertArrayEquals(new String[0], output.toFile().list());
        assertArrayEquals(new String[0], input.toFile().list());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void detectsPrivateRootCollisionsBeforeProbingAChildOfTheInput() throws IOException {
        Path state = directory.resolve("state");
        Path result = output.resolve("result");
        for (OutputPlan plan : List.of(
                OutputPlan.create(directory, output, input.resolve("missing"), scratch, result),
                OutputPlan.create(directory, output, state, input.resolve("temp"), result),
                OutputPlan.create(directory, output, state, state.resolve("temp"), result),
                OutputPlan.create(directory, output, output.resolve(".foliumprism"), scratch, null))) {
            assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
        }
        assertArrayEquals(new String[0], input.toFile().list());
    }

    @Test
    @EnabledIf("hasFileAccess")
    void rejectsAParentReplacedAfterConfirmingTheFinalNameWasFree() throws IOException {
        Path original = directory.resolve("original");
        SecureFileAccess files = new ForwardingFileAccess() {

            @Override
            public Entry lookup(Lookup request) throws WorkspaceException {
                Entry entry = super.lookup(request);
                if (request.root.equals(output)) {
                    assertNull(entry);
                    assertDoesNotThrow(() -> Files.move(output, original));
                    assertDoesNotThrow(() -> privateDirectory(output));
                }
                return entry;
            }
        };
        List<WorkspaceAccess.Root> roots = List.of(WorkspaceAccess.root(files, input, false));
        OutputPlan plan = OutputPlan.create(directory, directory, directory.resolve("state"), scratch,
                output.resolve("result"));
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> plan.preflight(files, roots)).reason());
        assertArrayEquals(new String[0], original.toFile().list());
        assertArrayEquals(new String[0], output.toFile().list());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    @EnabledIf("hasFileAccess")
    void requiresCreationRightsOnlyOnTheNearestExistingParent() throws IOException {
        Path parent = Files.createDirectory(directory.resolve("parent"));
        Path state = privateDirectory(directory.resolve("state"));
        Path result = output.resolve("result");
        List<OutputPlan> plans = List.of(
                OutputPlan.create(directory, directory, state, scratch, parent.resolve("result")),
                OutputPlan.create(directory, parent, state, scratch, null),
                OutputPlan.create(directory, directory, parent.resolve("missing/state"), scratch, result),
                OutputPlan.create(directory, directory, state, parent.resolve("missing/scratch"), result));
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            for (OutputPlan plan : plans) {
                assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
            }
        } finally {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        for (OutputPlan plan : plans) {
            preflight(plan);
        }
        assertArrayEquals(new String[0], parent.toFile().list());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    @EnabledIf("hasFileAccess")
    void checksDirectoryCreationSeparatelyFromFileCreation() throws Exception {
        Path parent = Files.createDirectory(directory.resolve("parent"));
        Path state = privateDirectory(directory.resolve("state"));
        OutputPlan plan = OutputPlan.create(directory, directory, state, scratch, parent.resolve("result"));
        assertEquals(0, new ProcessBuilder("/bin/chmod", "+a", "everyone deny add_file", parent.toString())
                .start().waitFor());
        preflight(plan);
        assertEquals(0, new ProcessBuilder("/bin/chmod", "+a", "everyone deny add_subdirectory", parent.toString())
                .start().waitFor());
        assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
        assertArrayEquals(new String[0], parent.toFile().list());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    @EnabledIf("hasFileAccess")
    void requiresPrivateExistingRootsButDoesNotTreatTheHomeAsAPrivateApplicationDirectory() throws IOException {
        Path home = Files.createDirectory(directory.resolve("home"));
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path state = privateDirectory(directory.resolve("state"));
        OutputPlan plan = OutputPlan.create(directory, home, state, scratch, null);
        preflight(plan);
        Path folium = privateDirectory(home.resolve(".foliumprism"));
        Path outputs = privateDirectory(folium.resolve("outputs"));
        for (Path root : List.of(folium, outputs, state, scratch)) {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-x---"));
            assertEquals(NOT_PRIVATE, assertThrows(WorkspaceException.class, () -> preflight(plan)).reason());
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        }
        preflight(plan);
    }

    private void preflight(OutputPlan plan) throws WorkspaceException {
        SecureFileAccess files = FileAccessProvider.current();
        plan.preflight(files, List.of(WorkspaceAccess.root(files, input, false)));
    }
}
