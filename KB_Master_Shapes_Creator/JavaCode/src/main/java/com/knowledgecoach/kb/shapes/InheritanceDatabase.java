package com.knowledgecoach.kb.shapes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Purpose: the versioned SQLite boundary of the reference corpus: connections, numbered migrations, build mutability.
 * Place: shared by every Reference* stage; writers call requireMutableBuild before changing build-owned rows.
 * Contract: foreign keys, WAL and a 60 s busy timeout are always on; published and superseded builds are immutable.
 * Verification: StageChainSmokeTest, SqliteToAuroraCopierTest.
 */
public final class InheritanceDatabase implements AutoCloseable {

    public static final int BUSY_TIMEOUT_MILLIS = 60_000;
    private final Path databasePath;
    private final Connection connection;

    private InheritanceDatabase(Path databasePath, Connection connection) {
        this.databasePath = databasePath;
        this.connection = connection;
    }

    public static InheritanceDatabase open(Path databaseFile) throws Exception {
        Path path = databaseFile.toAbsolutePath().normalize();
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        boolean success = false;
        try {
            configure(connection);
            InheritanceDatabase database = new InheritanceDatabase(path, connection);
            database.migrate();
            success = true;
            return database;
        } finally {
            if (!success) connection.close();
        }
    }

    private static void configure(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MILLIS);
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA synchronous = NORMAL");
        }
    }

    private void migrate() throws Exception {
        bootstrapVersionTable();
        for (InheritanceMigrations.Migration migration : InheritanceMigrations.all()) {
            AppliedMigration applied = readAppliedMigration(migration.version());
            if (applied != null) {
                if (!applied.checksum.equals(migration.checksum())) {
                    throw new IllegalStateException("Migration checksum changed after application: V"
                            + migration.version() + " " + migration.description());
                }
                continue;
            }
            applyMigration(migration);
        }
        int current = currentSchemaVersion();
        if (current != InheritanceMigrations.latestVersion()) {
            throw new IllegalStateException("Unexpected schema version " + current
                    + "; expected " + InheritanceMigrations.latestVersion());
        }
    }

    private void bootstrapVersionTable() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version INTEGER PRIMARY KEY,
                        description TEXT NOT NULL,
                        checksum TEXT NOT NULL CHECK (length(checksum) = 64),
                        applied_at TEXT NOT NULL
                    )""");
        }
    }

    private AppliedMigration readAppliedMigration(int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT description, checksum FROM schema_version WHERE version = ?")) {
            statement.setInt(1, version);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? new AppliedMigration(rows.getString(1), rows.getString(2)) : null;
            }
        }
    }

    private void applyMigration(InheritanceMigrations.Migration migration) throws Exception {
        inTransaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String sql : migration.statements()) statement.executeUpdate(sql);
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO schema_version(version, description, checksum, applied_at) VALUES(?,?,?,?)")) {
                insert.setInt(1, migration.version());
                insert.setString(2, migration.description());
                insert.setString(3, migration.checksum());
                insert.setString(4, Instant.now().toString());
                insert.executeUpdate();
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA user_version = " + migration.version());
            }
            return null;
        });
    }

    public int currentSchemaVersion() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
            return row.next() ? row.getInt(1) : 0;
        }
    }

    public SchemaVerification verifySchema() throws SQLException {
        SchemaVerification verification = new SchemaVerification();
        verification.databasePath = databasePath.toString();
        verification.schemaVersion = currentSchemaVersion();
        verification.expectedSchemaVersion = InheritanceMigrations.latestVersion();
        verification.foreignKeysEnabled = pragmaInt("foreign_keys") == 1;
        verification.busyTimeoutMillis = pragmaInt("busy_timeout");
        verification.journalMode = pragmaText("journal_mode");
        verification.integrityResult = pragmaText("integrity_check");
        verification.tables.addAll(readTables());

        for (String expected : InheritanceMigrations.expectedTables()) {
            if (!verification.tables.contains(expected)) verification.missingTables.add(expected);
        }
        for (String table : verification.tables) {
            if (table.startsWith("ref_") && !columns(table).contains("build_id")) {
                verification.columnErrors.add(table + " has no build_id");
            }
            if (table.startsWith("run_")) {
                Set<String> columns = columns(table);
                if (!columns.contains("inheritance_run_id")) {
                    verification.columnErrors.add(table + " has no inheritance_run_id");
                }
                if (!columns.contains("reference_build_id")) {
                    verification.columnErrors.add(table + " has no reference_build_id");
                }
            }
        }

        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) {
                verification.foreignKeyErrors.add(rows.getString(1) + " rowid=" + rows.getString(2)
                        + " parent=" + rows.getString(3) + " fk=" + rows.getString(4));
            }
        }
        verification.valid = verification.schemaVersion == verification.expectedSchemaVersion
                && verification.foreignKeysEnabled
                && verification.busyTimeoutMillis == BUSY_TIMEOUT_MILLIS
                && "wal".equalsIgnoreCase(verification.journalMode)
                && "ok".equalsIgnoreCase(verification.integrityResult)
                && verification.missingTables.isEmpty()
                && verification.columnErrors.isEmpty()
                && verification.foreignKeyErrors.isEmpty();
        return verification;
    }

    /** Proves that failed transaction work leaves no reference-build row behind. */
    public boolean verifyRollbackBehavior() throws Exception {
        String buildId = "__transaction_rollback_probe__";
        try (PreparedStatement cleanup = connection.prepareStatement(
                "DELETE FROM ref_build WHERE build_id = ?")) {
            cleanup.setString(1, buildId);
            cleanup.executeUpdate();
        }
        try {
            inTransaction(connection -> {
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO ref_build(
                            build_id, created_at, source_description, extractor_version,
                            status, active_flag, artifact_root, source_manifest_sha256)
                        VALUES(?,?,?,?,?,?,?,?)""")) {
                    insert.setString(1, buildId);
                    insert.setString(2, Instant.now().toString());
                    insert.setString(3, "rollback verification");
                    insert.setString(4, "test");
                    insert.setString(5, "STAGING");
                    insert.setInt(6, 0);
                    insert.setString(7, databasePath.getParent() == null ? "." : databasePath.getParent().toString());
                    insert.setString(8, "0".repeat(64));
                    insert.executeUpdate();
                }
                throw new RollbackProbeException();
            });
        } catch (RollbackProbeException expected) {
            // Expected: inTransaction must roll the inserted row back.
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM ref_build WHERE build_id = ?")) {
            query.setString(1, buildId);
            try (ResultSet row = query.executeQuery()) {
                return row.next() && row.getInt(1) == 0;
            }
        }
    }

    /** Proves that this connection actually rejects a child row with a nonexistent build. */
    public boolean verifyForeignKeyEnforcement() throws Exception {
        String formCode = "__foreign_key_probe__";
        try {
            inTransaction(connection -> {
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO ref_document(
                            build_id, source_title, family, form_code, source_path, source_hash,
                            extraction_mode, raw_document_json)
                        VALUES(?,?,?,?,?,?,?,?)""")) {
                    insert.setString(1, "__missing_build__");
                    insert.setString(2, "probe");
                    insert.setString(3, "probe");
                    insert.setString(4, formCode);
                    insert.setString(5, "probe");
                    insert.setString(6, "0".repeat(64));
                    insert.setString(7, "probe");
                    insert.setString(8, "{}");
                    insert.executeUpdate();
                }
                return null;
            });
            return false;
        } catch (SQLException expected) {
            return expected.getMessage() != null
                    && expected.getMessage().toLowerCase(Locale.ROOT).contains("foreign key");
        }
    }

    /** Proves that published build rows are rejected by the supported writer boundary. */
    public boolean verifyPublishedBuildGuard() throws Exception {
        String buildId = "__published_build_guard_probe__";
        try {
            inTransaction(connection -> {
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO ref_build(
                            build_id, created_at, source_description, extractor_version,
                            status, active_flag, artifact_root, source_manifest_sha256)
                        VALUES(?,?,?,?,?,?,?,?)""")) {
                    insert.setString(1, buildId);
                    insert.setString(2, Instant.now().toString());
                    insert.setString(3, "published guard verification");
                    insert.setString(4, "test");
                    insert.setString(5, "PUBLISHED");
                    insert.setInt(6, 0);
                    insert.setString(7, databasePath.getParent() == null ? "." : databasePath.getParent().toString());
                    insert.setString(8, "0".repeat(64));
                    insert.executeUpdate();
                }
                try {
                    requireMutableBuild(buildId);
                    throw new IllegalStateException("Published-build mutation guard did not reject the build");
                } catch (IllegalStateException expected) {
                    if (!expected.getMessage().contains("immutable")) throw expected;
                }
                throw new RollbackProbeException();
            });
            return false;
        } catch (RollbackProbeException expected) {
            return true;
        }
    }

    /** Fails before a writer changes reference rows belonging to an immutable build. */
    public void requireMutableBuild(String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM ref_build WHERE build_id = ?")) {
            statement.setString(1, buildId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Unknown reference build: " + buildId);
                String status = row.getString(1);
                if ("PUBLISHED".equals(status) || "SUPERSEDED".equals(status)) {
                    throw new IllegalStateException("Reference build is immutable in status "
                            + status + ": " + buildId);
                }
            }
        }
    }

    public <T> T inTransaction(TransactionWork<T> work) throws Exception {
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("Nested inheritance-database transactions are not supported");
        }
        connection.setAutoCommit(false);
        try {
            T result = work.run(connection);
            connection.commit();
            return result;
        } catch (Exception | Error e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                e.addSuppressed(rollbackFailure);
            }
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private Set<String> readTables() throws SQLException {
        Set<String> tables = new LinkedHashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT name FROM sqlite_master
                WHERE type = 'table' AND name NOT LIKE 'sqlite_%'
                ORDER BY name""");
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) tables.add(rows.getString(1));
        }
        return tables;
    }

    private Set<String> columns(String table) throws SQLException {
        if (!table.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException("Unsafe table: " + table);
        Set<String> columns = new LinkedHashSet<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) columns.add(rows.getString("name"));
        }
        return columns;
    }

    private int pragmaInt(String name) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("PRAGMA " + name)) {
            return row.next() ? row.getInt(1) : -1;
        }
    }

    private String pragmaText(String name) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("PRAGMA " + name)) {
            return row.next() ? row.getString(1) : null;
        }
    }

    public Path path() {
        return databasePath;
    }

    /** Flushes committed WAL pages into the main database file before hashing or archiving it. */
    public void checkpointWal() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }

    @FunctionalInterface
    public interface TransactionWork<T> {
        T run(Connection connection) throws Exception;
    }

    private record AppliedMigration(String description, String checksum) {}

    private static final class RollbackProbeException extends Exception {}

    public static final class SchemaVerification {
        public String databasePath;
        public int schemaVersion;
        public int expectedSchemaVersion;
        public boolean foreignKeysEnabled;
        public int busyTimeoutMillis;
        public String journalMode;
        public String integrityResult;
        public boolean valid;
        public Set<String> tables = new LinkedHashSet<>();
        public List<String> missingTables = new ArrayList<>();
        public List<String> columnErrors = new ArrayList<>();
        public List<String> foreignKeyErrors = new ArrayList<>();
    }
}
