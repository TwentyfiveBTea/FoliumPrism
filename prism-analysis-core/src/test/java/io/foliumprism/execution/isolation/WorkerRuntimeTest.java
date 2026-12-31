package io.foliumprism.execution.isolation;

import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.protocol.WorkerProtocol;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkerRuntimeTest {

    private WorkerRuntime runtime(String version, String arch, String java) {
        return new WorkerRuntime("Mac OS X", version, arch, Runtime.Version.parse(java),
                WorkerProtocol.VERSION, MacOsWorker.POLICY);
    }

    @Test
    void permitsIndependentUpdatesWithinTheSupportedFamilies() {
        assertTrue(runtime("26.3.1", "aarch64", "21.0.10+7-LTS").supported());
        assertTrue(runtime("26.9.42", "aarch64", "21.0.11+1").supported());
        assertTrue(runtime("26.0", "aarch64", "21").supported());
    }

    @Test
    void rejectsMissingCapabilitiesAndIncompatibleEnvironments() {
        for (String version : new String[]{"", "26.", "26.x", "26.1.invalid", "260.1", "27.1", "15.0"}) {
            assertFalse(runtime(version, "aarch64", "21").supported());
        }
        assertFalse(runtime("26.3", "x86_64", "21").supported());
        assertFalse(runtime("26.3", "aarch64", "21-ea").supported());
        assertFalse(runtime("26.3", "aarch64", "22").supported());
        assertFalse(new WorkerRuntime("Linux", "26.3", "aarch64", Runtime.version(), 1, MacOsWorker.POLICY).supported());
        assertFalse(new WorkerRuntime("Mac OS X", "26.3", "aarch64", Runtime.version(), 2, MacOsWorker.POLICY).supported());
        assertFalse(new WorkerRuntime("Mac OS X", "26.3", "aarch64", Runtime.version(), 1, "macos-app-sandbox-v2").supported());
    }
}
