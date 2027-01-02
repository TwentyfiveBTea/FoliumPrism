package io.foliumprism.application.budget;

import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProjectScaleTest {

    @Test
    void measurementsSeparateJavaAndConfigAndAccountForUndisclosedGaps() {
        Project first = new Project(1, "a", "app", "src");
        Project second = new Project(2, "b", "app", "src");
        List<File> files = List.of(new File(first, "A.java", Inclusion.JAVA, 12),
                new File(second, "X.java", Inclusion.GENERATED_JAVA, 3),
                new File(second, "app.yaml", Inclusion.EXPLICIT_CONFIG, 25));
        ProjectScale scale = ProjectScale.measure(new DiscoveryResult(List.of(first, second), files, List.of(),
                Map.of(DiscoveryReason.FILE_COUNT, 3), 15, 40, 0));
        assertEquals(2, scale.repositories());
        assertEquals(2, scale.javaFiles());
        assertEquals(1, scale.configFiles());
        assertEquals(15, scale.javaBytes());
        assertEquals(25, scale.configBytes());
        assertEquals(25, scale.largest());
        assertEquals(28, scale.largestModuleBytes());
        assertEquals(3, scale.skipped());
        assertFalse(scale.complete());
        assertEquals(6724, scale.copyReservation(true));
    }

    @Test
    void missingFilesDoNotProduceACompleteEstimate() {
        ProjectScale empty = ProjectScale.measure(new DiscoveryResult(List.of(), List.of(), List.of(),
                Map.of(), 0, 0, 0));
        assertFalse(empty.complete());
        assertEquals(0, empty.copyReservation(true));
    }
}
