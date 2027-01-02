package io.foliumprism.application.budget;

import io.foliumprism.api.task.TaskBudget;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static org.junit.jupiter.api.Assertions.*;

class AuthorizedBudgetTest {

    @Test
    void hostMayAuthorizeMoreButCallersCanOnlyNarrowTheirOwnGrant() {
        assertThrows(IllegalArgumentException.class, () -> new TaskBudget(Map.of(FILES, 10_001L)));
        TaskBudget grant = TaskBudget.authorized(Map.of(FILES, 20_000L, TEMP_BYTES, 1L << 31));
        assertTrue(grant.fits(FILES, 19_999, 1));
        assertFalse(grant.fits(FILES, 19_999, 2));
        assertEquals(1L << 31, grant.with(FILES, 12_000).limit(TEMP_BYTES));
        assertThrows(IllegalArgumentException.class, () -> grant.with(FILES, 12_000).with(FILES, 15_000));
        assertThrows(IllegalArgumentException.class, () -> TaskBudget.authorized(Map.of(FRAME_BYTES, 1_048_577L)));
        assertThrows(IllegalArgumentException.class, () -> TaskBudget.authorized(Map.of(FILES, 20_001L)));
        assertThrows(IllegalArgumentException.class, () -> TaskBudget.authorized(Map.of(TEMP_BYTES, Long.MAX_VALUE)));
        assertEquals(256L << 20, grant.limit(PACKAGE_BYTES));
    }
}
