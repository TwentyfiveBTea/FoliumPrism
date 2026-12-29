package io.foliumprism.cli;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.*;

class PrismCliTest {

    @Test
    void helpNeedsNoWorkerOrWorkspace() {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        assertEquals(0, PrismCli.execute(new PrintWriter(out), new PrintWriter(err), "--help"));
        assertTrue(out.toString().contains("--self-test"));
        assertTrue(err.toString().isEmpty());
    }

    @Test
    void unknownArgumentsAreNotEchoed() {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        assertEquals(2, PrismCli.execute(new PrintWriter(out), new PrintWriter(err), "--workspace=SYNTHETIC_PRIVATE"));
        assertTrue(out.toString().isEmpty());
        assertFalse(err.toString().isEmpty());
        assertFalse(err.toString().contains("SYNTHETIC_PRIVATE"));
    }

    @Test
    void onlyCliProvidesTheLoggingBackend() {
        assertEquals("org.slf4j.simple.SimpleLoggerFactory", LoggerFactory.getILoggerFactory().getClass().getName());
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.eclipse.jdt.core.dom.ASTParser"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("io.foliumprism.worker.WorkerProbe"));
    }
}
