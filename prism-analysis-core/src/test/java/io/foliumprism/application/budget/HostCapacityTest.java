package io.foliumprism.application.budget;

import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class HostCapacityTest {

    @Test
    void sharedVolumeMustCoverAllWritesAndKeepFreeSpace() {
        HostCapacity.Disk disk = new HostCapacity.Disk(1, 512L << 20);
        HostCapacity.Storage shared = new HostCapacity.Storage(disk, disk, disk);
        assertTrue(shared.fits(0, 128L << 20, 128L << 20));
        assertFalse(shared.fits(1, 128L << 20, 128L << 20));
        assertFalse(shared.fits(Long.MAX_VALUE, 1, 0));
        HostCapacity.Storage separate = new HostCapacity.Storage(disk, disk, new HostCapacity.Disk(2, 512L << 20));
        assertTrue(separate.fits(1, 128L << 20, 256L << 20));
        assertFalse(separate.fits(0, -1, 0));
    }

    @Test
    void probesOnlyTrustedExistingLocationsAndReportsAdmission(@TempDir Path root) throws IOException {
        UUID workspace = UUID.randomUUID();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             ExecutionResources.Reservation reservation = resources.reserveAdmission(workspace)) {
            HostCapacity host = HostCapacity.inspect(resources, workspace, root, root, root);
            assertEquals(1, host.usage().workspaceTasks());
            assertTrue(host.processors() >= 1);
            assertTrue(host.heapAvailable() <= Runtime.getRuntime().maxMemory());
            assertThrows(IOException.class, () -> HostCapacity.inspect(resources, workspace, root, root, root.resolve("missing")));
        }
    }
}
