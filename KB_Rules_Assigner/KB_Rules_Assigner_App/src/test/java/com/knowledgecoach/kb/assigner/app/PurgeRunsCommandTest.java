package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PurgeRunsCommandTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path runDb;

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        runDb = temp.resolve("runs.db");
        RunDatabase database = RunDatabase.open(runDb);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            for (String run : new String[] {"studio-t-X-1-1", "studio-t-X-1-2", "other"}) {
                s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                        + " VALUES ('" + run + "','b1','SUCCEEDED','{}','2026-01-01')");
            }
        }
    }

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private int runs() throws Exception {
        try (Connection c = RunDatabase.open(runDb).connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM run_inheritance")) {
            return r.getInt(1);
        }
    }

    @Test
    void aPrefixRemovesItsRunsAndKeepsTheOthers() throws Exception {
        assertEquals(0, run("purge-runs", "--run-db", runDb.toString(), "--run-prefix", "studio-t-X-1-", "--vacuum"), errBytes.toString(StandardCharsets.UTF_8));

        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("Removed 2 run(s)"), outBytes.toString(StandardCharsets.UTF_8));
        assertEquals(1, runs());
    }

    @Test
    void aDryRunOnlyCounts() throws Exception {
        assertEquals(0, run("purge-runs", "--run-db", runDb.toString(), "--run-id", "other", "--dry-run"));

        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("Would remove 1 run(s)"));
        assertEquals(3, runs());
    }

    @Test
    void aBlankSelectionAndAMissingSelectionAreRefused() throws Exception {
        assertEquals(1, run("purge-runs", "--run-db", runDb.toString(), "--run-prefix", " "));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("blank"));
        assertEquals(1, run("purge-runs", "--run-db", runDb.toString()));
        assertEquals(3, runs());
    }

    @Test
    void aMissingDatabaseIsNotAnError(@TempDir Path other) {
        assertEquals(0, run("purge-runs", "--run-db", other.resolve("none.db").toString(), "--run-prefix", "studio-"));

        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("nothing to remove"));
        assertFalse(Files.exists(other.resolve("none.db")), "no database is created");
    }
}
