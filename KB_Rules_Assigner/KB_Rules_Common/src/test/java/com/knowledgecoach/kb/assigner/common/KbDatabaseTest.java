package com.knowledgecoach.kb.assigner.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbDatabaseTest {

    private static final String HASH = "a".repeat(64);

    /** A tiny stand-in for a KB file: only the two tables the reader touches. */
    private static Path kb(Path dir, int schemaVersion, String... buildRows) throws SQLException {
        Path file = dir.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (" + schemaVersion + ", 'x', '" + HASH + "', 'now')");
            for (String row : buildRows) {
                String[] p = row.split(":");
                s.executeUpdate("INSERT INTO ref_build VALUES ('" + p[0] + "', '2026-01-01', '" + p[1] + "', 0, '" + HASH + "')");
            }
        }
        return file;
    }

    @Test
    void opensSupportedKbAndListsBuilds(@TempDir Path dir) throws Exception {
        KbDatabase db = KbDatabase.open(kb(dir, 11, "b1:VALIDATING", "b2:STAGING"));
        assertEquals(11, db.schemaVersion());
        assertEquals(List.of("b1", "b2"), db.builds().stream().map(KbDatabase.BuildInfo::buildId).toList());
    }

    @Test
    void missingFileIsRejectedAndNotCreated(@TempDir Path dir) {
        Path missing = dir.resolve("nope.db");
        assertThrows(IllegalArgumentException.class, () -> KbDatabase.open(missing));
        assertFalse(Files.exists(missing));
    }

    @Test
    void unsupportedSchemaVersionIsRejected(@TempDir Path dir) throws Exception {
        assertThrows(IllegalStateException.class, () -> KbDatabase.open(kb(dir, 10)));
        Path newer = Files.createDirectory(dir.resolve("newer"));
        assertThrows(IllegalStateException.class, () -> KbDatabase.open(kb(newer, 12)));
    }

    @Test
    void connectionsRefuseWrites(@TempDir Path dir) throws Exception {
        KbDatabase db = KbDatabase.open(kb(dir, 11, "b1:VALIDATING"));
        try (Connection c = db.connect(); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE ref_build SET status = 'PUBLISHED'"));
        }
    }

    @Test
    void onlyUsableBuildIsChosenWhenNoIdIsGiven(@TempDir Path dir) throws Exception {
        KbDatabase db = KbDatabase.open(kb(dir, 11, "b1:VALIDATING", "b2:STAGING"));
        KbDatabase.BuildInfo build = db.requireBuild(null);
        assertEquals("b1", build.buildId());
        assertTrue(build.shadowOnly());
    }

    @Test
    void severalUsableBuildsNeedAnExplicitId(@TempDir Path dir) throws Exception {
        KbDatabase db = KbDatabase.open(kb(dir, 11, "b1:VALIDATING", "b2:PUBLISHED"));
        assertThrows(IllegalArgumentException.class, () -> db.requireBuild(" "));
        assertFalse(db.requireBuild("b2").shadowOnly());
    }

    @Test
    void stagingAndUnknownBuildsAreRefused(@TempDir Path dir) throws Exception {
        KbDatabase db = KbDatabase.open(kb(dir, 11, "b1:VALIDATING", "b2:STAGING"));
        assertThrows(IllegalStateException.class, () -> db.requireBuild("b2"));
        assertThrows(IllegalArgumentException.class, () -> db.requireBuild("zzz"));
    }
}
