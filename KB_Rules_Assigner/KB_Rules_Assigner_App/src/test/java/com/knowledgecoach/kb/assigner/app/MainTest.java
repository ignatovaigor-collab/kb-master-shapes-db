package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void initRunDbCreatesAValidDatabase(@TempDir Path dir) {
        assertEquals(0, run("init-run-db", "--run-db", dir.resolve("runs.db").toString()));
        assertTrue(out().contains("OK"), out());
    }

    @Test
    void checkKbSelectsTheShadowBuild(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("kc_reference.db");
        String hash = "a".repeat(64);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + hash + "', 'now')");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + hash + "')");
        }
        assertEquals(0, run("check-kb", "--kb-db", file.toString()));
        assertTrue(out().contains("Selected build: b1 (shadow runs only)"), out());
    }

    @Test
    void missingKbFileFailsWithAMessage(@TempDir Path dir) {
        assertEquals(1, run("check-kb", "--kb-db", dir.resolve("nope.db").toString()));
        assertTrue(err().contains("KB database not found"), err());
    }

    @Test
    void anOptionNameIsNotAcceptedAsAValue(@TempDir Path dir) {
        assertEquals(1, run("init-run-db", "--run-db", "--oops"));
        assertTrue(err().contains("needs a value"), err());
    }

    @Test
    void initRunDbRefusesAKbFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY)");
        }
        assertEquals(1, run("init-run-db", "--run-db", file.toString()));
        assertTrue(err().contains("refusing to write"), err());
    }

    @Test
    void usageAndArgumentErrors() {
        assertEquals(2, run());
        assertEquals(2, run("frobnicate"));
        assertEquals(1, run("check-kb", "--oops", "x"));
        assertEquals(1, run("init-run-db"));
        assertEquals(0, run("help"));
    }
}
