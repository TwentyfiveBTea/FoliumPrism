package io.foliumprism.application.budget;

import io.foliumprism.application.budget.BudgetCalibration.Forecast;
import io.foliumprism.workspace.discovery.ProjectScale;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BudgetCalibrationTest {

    private ProjectScale scale(int bytes, boolean complete) {
        return new ProjectScale(2, 10, 2, 0, bytes, 0, bytes / 2, bytes / 2, bytes / 2, 20, Map.of(), complete);
    }

    @Test
    void refusesExtrapolationAndNeverTreatsPartialCoverageAsCalibrationData() {
        BudgetCalibration model = new BudgetCalibration();
        assertTrue(model.predict(scale(100, true)).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> model.observe(scale(100, false), new Forecast(10, 3, 1000, 1)));
        for (int i = 0; i < 3; i++) {
            model.observe(scale(100, true), new Forecast(10, 3, 1000, 20));
        }
        assertEquals(new Forecast(20, 6, 2000, 20), model.predict(scale(200, true)).orElseThrow());
        assertTrue(model.predict(scale(201, true)).isEmpty());
        assertTrue(model.predict(scale(100, false)).isEmpty());
    }
}
