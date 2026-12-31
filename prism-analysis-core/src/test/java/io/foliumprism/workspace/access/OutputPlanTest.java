package io.foliumprism.workspace.access;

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
import java.util.List;
import java.util.UUID;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 只在虚构目录预检产物位置，不分配实际运行号或安装产物
 */
@Timeout(10)
class OutputPlanTest extends WorkspaceDirectories {

    @Test
    void resolvesEachRunUnderHomeAndUsesExplicitDestinationAsIs() throws WorkspaceException {
        Path home = directory.resolve("home");
        Path state = directory.resolve("state");
        UUID workspace = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        OutputPlan defaults = OutputPlan.create(input, home, state, scratch, null);
        assertEquals(home.resolve(".foliumprism/outputs/" + workspace + "/" + run), defaults.resolve(workspace, run));
        assertNotEquals(defaults.resolve(workspace, run), defaults.resolve(workspace, UUID.randomUUID()));
        Path result = directory.resolve("Order Results");
        for (Path custom : new Path[]{Path.of("../Order Results"), result}) {
            OutputPlan explicit = OutputPlan.create(input, home, state, scratch, custom);
            assertEquals(result, explicit.resolve(workspace, run));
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
