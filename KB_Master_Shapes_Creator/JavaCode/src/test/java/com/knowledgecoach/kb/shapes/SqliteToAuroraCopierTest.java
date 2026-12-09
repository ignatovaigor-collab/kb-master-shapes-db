package com.knowledgecoach.kb.shapes;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteToAuroraCopierTest {

    private static final String SHA = "0".repeat(64);

    @TempDir
    Path dir;

    /** The real schema; the migrations also fill schema_version, which is real data to copy. */
    private Path newSource() throws Exception {
        Path file = dir.resolve("source.db");
        InheritanceDatabase.open(file).close();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            seed(connection);
        }
        return file;
    }

    /** The real schema with every table empty, as Aurora would be before the copy. */
    private Path newTarget() throws Exception {
        Path file = dir.resolve("target.db");
        InheritanceDatabase.open(file).close();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM schema_version");
        }
        return file;
    }

    private static void seed(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO ref_build (build_id, created_at, extractor_version, status,"
                    + " artifact_root, source_manifest_sha256) VALUES ('b1', '2026-12-08', 'test', 'STAGING', 'root',"
                    + " '" + SHA + "')");
            statement.execute("INSERT INTO ref_document (document_id, build_id, source_title, family, form_code,"
                    + " source_path, source_hash, extraction_mode, raw_document_json)"
                    + " VALUES (7, 'b1', 'T', 'AID', 'AID-1', 'p', '" + SHA + "', 'HTML', '{\"k\":\"v\"}')");
            statement.execute("INSERT INTO ref_document_object (object_pk, build_id, document_id, canonical_id,"
                    + " parent_object_pk, object_type, source_layer, sequence_index, raw_object_json) VALUES"
                    + " (9, 'b1', 7, 'c9', NULL, 'TABLE', 'HTML', 0, '{}'),"
                    + " (5, 'b1', 7, 'c5', 9, 'CELL', 'HTML', 1, '{}')");
            statement.execute("INSERT INTO ref_table_shape (shape_id, build_id, family, normalized_signature,"
                    + " structural_signature, raw_shape_json) VALUES ('S1', 'b1', 'AID', 'n', 's', '{}')");
            statement.execute("INSERT INTO ref_table_shape_source (shape_source_pk, build_id, shape_id, document_id,"
                    + " table_object_pk) VALUES (40, 'b1', 'S1', 7, 9)");
            statement.execute("INSERT INTO ref_cell_anchor (anchor_id, build_id, shape_id, raw_anchor_json)"
                    + " VALUES ('A1', 'b1', 'S1', '{}')");
            statement.execute("INSERT INTO ref_table_shape_rule (build_id, shape_id, rule_id, assignment_count,"
                    + " eligible_occurrence_count, assignment_rate, distinct_document_count, distinct_form_count)"
                    + " VALUES ('b1', 'S1', 'R1', 1, 4, 0.25, 1, 1)");
        }
    }

    private static List<String> tables(Connection connection) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
                     + " AND name NOT LIKE 'sqlite%' ORDER BY name")) {
            while (rows.next()) tables.add(rows.getString(1));
        }
        return tables;
    }

    private static long count(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            row.next();
            return row.getLong(1);
        }
    }

    @Test
    void copiesEveryTableWithItsKeysUnchanged() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        List<String> finished = new ArrayList<>();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {

            Map<String, Long> copied = SqliteToAuroraCopier.copy(source, target, (table, rows) -> finished.add(table));

            List<String> tables = tables(source);
            assertTrue(tables.size() > 30);
            assertEquals(tables, List.copyOf(copied.keySet()));
            assertEquals(tables, finished);
            for (String table : tables) assertEquals(count(source, table), count(target, table), table);
            assertTrue(count(target, "schema_version") > 0);

            try (Statement statement = target.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "SELECT object_pk, parent_object_pk FROM ref_document_object ORDER BY object_pk")) {
                assertTrue(rows.next());
                assertEquals(5, rows.getLong(1));
                assertEquals(9, rows.getLong(2));
                assertTrue(rows.next());
                assertEquals(9, rows.getLong(1));
                assertEquals(0, rows.getLong(2));
                assertTrue(rows.wasNull());
            }
            try (Statement statement = target.createStatement();
                 ResultSet row = statement.executeQuery("SELECT shape_source_pk, document_id, table_object_pk"
                         + " FROM ref_table_shape_source")) {
                assertTrue(row.next());
                assertEquals(40, row.getLong(1));
                assertEquals(7, row.getLong(2));
                assertEquals(9, row.getLong(3));
            }
            try (Statement statement = target.createStatement();
                 ResultSet row = statement.executeQuery("SELECT raw_document_json FROM ref_document")) {
                assertTrue(row.next());
                assertEquals("{\"k\":\"v\"}", row.getString(1));
            }
            try (Statement statement = target.createStatement();
                 ResultSet row = statement.executeQuery("SELECT assignment_rate FROM ref_table_shape_rule")) {
                assertTrue(row.next());
                assertEquals(0.25, row.getDouble(1));
            }
        }
    }

    @Test
    void loadsInAnyOrderWhenTheTargetEnforcesForeignKeys() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            try (Statement statement = target.createStatement()) {
                // ref_cell_anchor sorts before its parent ref_table_shape, and object 5 points at object 9
                statement.execute("PRAGMA foreign_keys = ON");
            }

            Map<String, Long> copied = SqliteToAuroraCopier.copy(source, target, (table, rows) -> { });

            assertEquals(1L, copied.get("ref_cell_anchor"));
            assertEquals(2, count(target, "ref_document_object"));
        }
    }

    @Test
    void flushesBatchesInTheMiddleOfATable() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            try (Statement statement = source.createStatement()) {
                for (int pk = 20; pk < 25; pk++) {
                    statement.execute("INSERT INTO ref_document_object (object_pk, build_id, document_id, canonical_id,"
                            + " object_type, source_layer, sequence_index, raw_object_json)"
                            + " VALUES (" + pk + ", 'b1', 7, 'c" + pk + "', 'CELL', 'HTML', " + pk + ", '{}')");
                }
            }

            Map<String, Long> copied = SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }, 2);

            assertEquals(7L, copied.get("ref_document_object"));
            assertEquals(7, count(target, "ref_document_object"));
        }
    }

    @Test
    void rollsBackWhenTheTargetStoresADifferentRowCount() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            try (Statement statement = target.createStatement()) {
                // a later table, so the earlier ones are already written when the count check fails
                statement.execute("CREATE TRIGGER drop_row AFTER INSERT ON ref_table_shape_rule BEGIN"
                        + " DELETE FROM ref_table_shape_rule WHERE shape_rule_pk = NEW.shape_rule_pk; END");
            }

            IllegalStateException mismatch = assertThrows(IllegalStateException.class,
                    () -> SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }));

            assertTrue(mismatch.getMessage().contains("ref_table_shape_rule"));
            assertEquals(0, count(target, "ref_build"));
            assertEquals(0, count(target, "ref_document_object"));
        }
    }

    @Test
    void refusesAMissingFileAndASourceWithoutTables() throws Exception {
        SqliteToAuroraCopier.AuroraConfig config =
                new SqliteToAuroraCopier.AuroraConfig("jdbc:sqlite::memory:", "user", "password");
        assertThrows(IllegalArgumentException.class,
                () -> SqliteToAuroraCopier.copy(dir.resolve("missing.db"), config, (table, rows) -> { }));

        try (Connection source = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection target = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            IllegalStateException empty = assertThrows(IllegalStateException.class,
                    () -> SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }));
            assertTrue(empty.getMessage().contains("no tables"));
        }
    }

    @Test
    void rejectsBadCommandLines() {
        assertThrows(IllegalArgumentException.class, () -> SqliteToAuroraCopier.main(new String[] {"--bogus"}));
        assertThrows(IllegalArgumentException.class, () -> SqliteToAuroraCopier.main(new String[] {}));
        assertThrows(IllegalArgumentException.class, () -> SqliteToAuroraCopier.main(new String[] {"--db"}));
    }

    @Test
    void refusesANonEmptyTargetTableAndCopiesNothing() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to);
             Statement statement = target.createStatement()) {
            statement.execute("INSERT INTO ref_build (build_id, created_at, extractor_version, status,"
                    + " artifact_root, source_manifest_sha256) VALUES ('old', 'x', 'test', 'STAGING', 'root',"
                    + " '" + SHA + "')");

            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }));

            assertTrue(refused.getMessage().contains("ref_build"));
            assertEquals(0, count(target, "ref_document"));
        }
    }

    @Test
    void refusesASourceWithForeignKeyViolations() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            try (Statement statement = source.createStatement()) {
                statement.execute("INSERT INTO ref_table_shape (shape_id, build_id, family, normalized_signature,"
                        + " structural_signature, raw_shape_json) VALUES ('S9', 'missing', 'AID', 'n', 's', '{}')");
            }

            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }));

            assertTrue(refused.getMessage().contains("foreign key"));
            assertEquals(0, count(target, "ref_build"));
        }
    }

    @Test
    void rollsBackEarlierTablesWhenALaterInsertFails() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + from);
             Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            try (Statement statement = target.createStatement()) {
                // schema_version sorts last, so every other table has been written when this one fails
                statement.execute("CREATE TRIGGER block_last BEFORE INSERT ON schema_version"
                        + " BEGIN SELECT RAISE(ABORT, 'blocked'); END");
            }

            assertThrows(SQLException.class, () -> SqliteToAuroraCopier.copy(source, target, (table, rows) -> { }));

            assertEquals(0, count(target, "ref_build"));
            assertEquals(0, count(target, "ref_document_object"));
            assertTrue(target.getAutoCommit());
        }
    }

    @Test
    void copiesFromAFileUsingTheConfiguredConnection() throws Exception {
        Path from = newSource();
        Path to = newTarget();
        SqliteToAuroraCopier.AuroraConfig config =
                new SqliteToAuroraCopier.AuroraConfig("jdbc:sqlite:" + to, "user", "password");

        Map<String, Long> copied = SqliteToAuroraCopier.copy(from, config, (table, rows) -> { });

        assertEquals(1L, copied.get("ref_build"));
        try (Connection target = DriverManager.getConnection("jdbc:sqlite:" + to)) {
            assertEquals(1, count(target, "ref_cell_anchor"));
        }
    }

    @Test
    void readsConfigAndHidesThePassword() throws Exception {
        Path file = dir.resolve("AWS_Aurora.config");
        Files.writeString(file, "jdbc.url=jdbc:mysql://host:3306/db\nusername=copier\npassword=s3cret\n");

        SqliteToAuroraCopier.AuroraConfig config = SqliteToAuroraCopier.AuroraConfig.load(file);

        assertEquals("jdbc:mysql://host:3306/db", config.jdbcUrl());
        assertEquals("copier", config.username());
        assertEquals("s3cret", config.password());
        assertFalse(config.toString().contains("s3cret"));
    }

    @Test
    void keepsWhitespaceInThePassword() throws Exception {
        Path file = dir.resolve("AWS_Aurora.config");
        Files.writeString(file, "jdbc.url = jdbc:mysql://host/db \nusername= copier \npassword=ab c \n");

        SqliteToAuroraCopier.AuroraConfig config = SqliteToAuroraCopier.AuroraConfig.load(file);

        assertEquals("jdbc:mysql://host/db", config.jdbcUrl());
        assertEquals("copier", config.username());
        assertEquals("ab c ", config.password());
    }

    @Test
    void namesTheMissingConfigKeyWithoutItsValue() throws Exception {
        Path file = dir.resolve("AWS_Aurora.config");
        Files.writeString(file, "jdbc.url=jdbc:mysql://host/db\nusername=copier\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> SqliteToAuroraCopier.AuroraConfig.load(file));

        assertTrue(error.getMessage().contains("password"));
    }
}
