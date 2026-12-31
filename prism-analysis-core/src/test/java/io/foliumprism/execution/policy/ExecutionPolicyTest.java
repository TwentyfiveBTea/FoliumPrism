package io.foliumprism.execution.policy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionPolicyTest {

    @Test
    void onlyAllowsTighterHostLimitsAndRejectsInconsistentValues() {
        assertEquals(new ExecutionPolicy(4, 2, 1, 2_000), ExecutionPolicy.defaults());
        assertDoesNotThrow(() -> new ExecutionPolicy(2, 1, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(0, 1, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(1, 2, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(5, 2, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, 3, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, -1, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, 2, 0, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, 2, 2, 500));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, 2, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionPolicy(4, 2, 1, 2_001));
    }
}
