package com.knowledgecoach.kb.assigner.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunDatabaseTest {

    private static int count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    @Test
    void createsAndVerifiesTheSchema(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("sub").resolve("runs.db"));
        RunDatabase.Verification v = db.verify();
        assertTrue(v.valid(), v.toString());
        assertEquals(RunMigrations.latestVersion(), v.schemaVersion());
        assertTrue(v.crossFileReferences().isEmpty());
    }

    @Test
    void reopeningDoesNotReapplyMigrations(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase.open(file);
        RunDatabase db = RunDatabase.open(file);
        try (Connection c = db.connect()) {
            assertEquals(RunMigrations.all().size(), count(c, "SELECT COUNT(*) FROM assigner_schema_version"));
        }
    }

    @Test
    void changedChecksumStopsOpen(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase db = RunDatabase.open(file);
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE assigner_schema_version SET checksum = '" + "0".repeat(64) + "' WHERE version = 1");
        }
        assertThrows(IllegalStateException.class, () -> RunDatabase.open(file));
    }

    @Test
    void foreignKeysAreEnforced(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO run_document(inheritance_run_id, reference_build_id, document_code, status) VALUES('r', 'b', 'AID-1', 'NEW')"));
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO judgement_document(job_id, document_code, attempt, status) VALUES('nojob', 'AID-1', 1, 'NEW')"));
        }
    }

    @Test
    void judgementRowsFollowTheirJobAndRun(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO judgement_job(job_id, status, created_at) VALUES('j', 'RUNNING', 'now')");
            s.executeUpdate("INSERT INTO judgement_document(job_id, document_code, attempt, status) VALUES('j', 'AID-1', 1, 'RUNNING')");
            s.executeUpdate("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status) VALUES('j', 'AID-1', 1, 'c1', 'DONE')");
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status) VALUES('j', 'AID-2', 1, 'missing-run', 'NEW')"));
            s.executeUpdate("DELETE FROM judgement_job WHERE job_id = 'j'");
            assertEquals(0, count(c, "SELECT COUNT(*) FROM judgement_chunk"));
            assertEquals(0, count(c, "SELECT COUNT(*) FROM judgement_document"));
        }
    }

    @Test
    void callLogRowsFollowTheirJobAndDocument(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO judgement_job(job_id, status, created_at) VALUES('j', 'RUNNING', 'now')");
            s.executeUpdate("INSERT INTO judgement_document(job_id, document_code, attempt, status) VALUES('j', 'AID-1', 1, 'RUNNING')");
            s.executeUpdate("INSERT INTO judgement_job_request VALUES('j', 'sys', 'pre', 'n', '{}', '{}', 'now')");
            s.executeUpdate("INSERT INTO judgement_attempt(job_id, document_code, attempt, chunk_name, try_no, started_at, outcome) VALUES('j', 'AID-1', 1, 'c1', 1, 'now', 'OK')");
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO judgement_attempt(job_id, document_code, attempt, chunk_name, try_no, started_at, outcome) VALUES('j', 'AID-9', 1, 'c1', 1, 'now', 'OK')"));
            s.executeUpdate("DELETE FROM judgement_job WHERE job_id = 'j'");
            assertEquals(0, count(c, "SELECT COUNT(*) FROM judgement_attempt"));
            assertEquals(0, count(c, "SELECT COUNT(*) FROM judgement_job_request"));
        }
    }

    @Test
    void verifyReportsAReferenceToATableOutsideTheFile(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE stray (x TEXT REFERENCES ref_build(build_id))");
        }
        RunDatabase.Verification v = db.verify();
        assertFalse(v.valid());
        assertTrue(v.crossFileReferences().contains("stray -> ref_build"), v.crossFileReferences().toString());
    }

    @Test
    void refusesAnExistingNonRunDatabaseWithoutWritingToIt(@TempDir Path dir) throws Exception {
        Path kb = dir.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY)");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY)");
        }
        byte[] before = Files.readAllBytes(kb);
        assertThrows(IllegalStateException.class, () -> RunDatabase.open(kb));
        assertArrayEquals(before, Files.readAllBytes(kb));
        assertFalse(Files.exists(dir.resolve("kc_reference.db-wal")));
        assertFalse(Files.exists(dir.resolve("kc_reference.db-shm")));
    }

    @Test
    void aKbReferenceMustNameTheBuildOfItsRun(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        String hash = "b".repeat(64);
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id, reference_build_id, status, configuration_json, started_at)"
                    + " VALUES('r1', 'b1', 'RUNNING', '{}', 'now')");
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO run_kb_reference VALUES('r1', 'b2', 'kb.db', 11, 'VALIDATING', '" + hash + "', 'now')"));
            s.executeUpdate("INSERT INTO run_kb_reference VALUES('r1', 'b1', 'kb.db', 11, 'VALIDATING', '" + hash + "', 'now')");
        }
    }

    @Test
    void failedMigrationLeavesNothingBehind(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE assigner_schema_version (version INTEGER PRIMARY KEY, description TEXT NOT NULL,"
                    + " checksum TEXT NOT NULL CHECK (length(checksum) = 64), applied_at TEXT NOT NULL)");
            s.executeUpdate("CREATE TABLE run_document (x TEXT)");
        }
        assertThrows(SQLException.class, () -> RunDatabase.open(file));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            assertEquals(0, count(c, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'run_inheritance'"));
            assertEquals(0, count(c, "SELECT COUNT(*) FROM assigner_schema_version"));
        }
    }

    @Test
    void verifyReportsAMissingIndexAndAnUnrecordedMigration(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("DROP INDEX ix_run_gate_status");
            s.executeUpdate("DELETE FROM assigner_schema_version WHERE version = 3");
        }
        RunDatabase.Verification v = db.verify();
        assertFalse(v.valid());
        assertTrue(v.missingIndexes().contains("ix_run_gate_status"), v.missingIndexes().toString());
        assertTrue(v.migrationProblems().contains("V3 is not recorded"), v.migrationProblems().toString());
    }

    @Test
    void verifyReportsAnExpectedIndexNameOnTheWrongTable(@TempDir Path dir) throws Exception {
        RunDatabase db = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("DROP INDEX ix_run_gate_status");
            s.executeUpdate("CREATE INDEX ix_run_gate_status ON run_document(status)");
        }
        RunDatabase.Verification v = db.verify();
        assertFalse(v.valid());
        assertTrue(v.missingIndexes().stream().anyMatch(m -> m.startsWith("ix_run_gate_status (on run_document")),
                v.missingIndexes().toString());
    }

    @Test
    void refusesAKbEvenWhenItAlsoHasTheRunMarkerTable(@TempDir Path dir) throws Exception {
        Path kb = dir.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY)");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY)");
            s.executeUpdate("CREATE TABLE assigner_schema_version (version INTEGER PRIMARY KEY)");
        }
        byte[] before = Files.readAllBytes(kb);
        assertThrows(IllegalStateException.class, () -> RunDatabase.open(kb));
        assertArrayEquals(before, Files.readAllBytes(kb));
        assertFalse(Files.exists(dir.resolve("kc_reference.db-wal")));
    }

    @Test
    void aGapOrAnUnknownVersionInTheHistoryStopsOpenBeforeAnythingIsApplied(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase db = RunDatabase.open(file);
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM assigner_schema_version WHERE version = 2");
        }
        IllegalStateException gap = assertThrows(IllegalStateException.class, () -> RunDatabase.open(file));
        assertTrue(gap.getMessage().contains("gap"), gap.getMessage());

        Path other = dir.resolve("runs2.db");
        RunDatabase second = RunDatabase.open(other);
        try (Connection c = second.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO assigner_schema_version VALUES (99, 'future', '" + "1".repeat(64) + "', 'now')");
        }
        IllegalStateException unknown = assertThrows(IllegalStateException.class, () -> RunDatabase.open(other));
        assertTrue(unknown.getMessage().contains("Unknown migration V99"), unknown.getMessage());
    }
}
