package com.knowledgecoach.kb.assigner.common;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.sqlite.SQLiteConfig;

/**
 * Purpose: the one SQLite file that holds every assignment run, its Final Judgement jobs and later extension results.
 * Place: written by the matcher and consolidator stages; the KB a run used is recorded, never joined by foreign key.
 * Contract: open() creates a new file or migrates a run database; any other existing database is refused.
 * Verification: RunDatabaseTest.
 */
public final class RunDatabase {

    public static final int BUSY_TIMEOUT_MILLIS = 60_000;

    /** Outcome of {@link #verify()}; valid only when all lists are empty and version and integrity are right. */
    public record Verification(boolean valid, int schemaVersion, int expectedSchemaVersion, String integrity,
            List<String> missingTables, List<String> missingIndexes, List<String> migrationProblems,
            List<String> crossFileReferences, List<String> foreignKeyErrors) {}

    private final Path file;
    private final String url;

    private RunDatabase(Path file) {
        this.file = file;
        this.url = "jdbc:sqlite:" + file;
    }

    public static RunDatabase open(Path databaseFile) throws SQLException {
        Path path = databaseFile.toAbsolutePath().normalize();
        requireNewOrRunDatabase(path);
        try {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot create the folder of " + path, e);
        }
        RunDatabase database = new RunDatabase(path);
        database.migrate();
        return database;
    }

    /** Decides by content, so a path alias of a KB file is refused too; nothing is written before this passes. */
    private static void requireNewOrRunDatabase(Path path) throws SQLException {
        if (!Files.exists(path)) return;
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException(path + " is not a file");
        try {
            if (Files.size(path) == 0) return;
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot read the size of " + path, e);
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        Set<String> tables = new LinkedHashSet<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path, config.toProperties());
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
            while (rows.next()) tables.add(rows.getString(1));
        }
        if (tables.contains("schema_version") || tables.stream().anyMatch(t -> t.startsWith("ref_"))) {
            throw new IllegalStateException(path + " holds KB reference tables; refusing to write to it");
        }
        if (!tables.contains("assigner_schema_version")) {
            throw new IllegalStateException(path + " is an existing database but not a run database; refusing to write to it");
        }
    }

    /** A new connection with foreign keys on, WAL and a 60 s busy timeout; the caller closes it. */
    public Connection connect() throws SQLException {
        Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MILLIS);
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA synchronous = NORMAL");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    public Path file() {
        return file;
    }

    private void migrate() throws SQLException {
        try (Connection connection = connect()) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS assigner_schema_version (
                            version INTEGER PRIMARY KEY,
                            description TEXT NOT NULL,
                            checksum TEXT NOT NULL CHECK (length(checksum) = 64),
                            applied_at TEXT NOT NULL
                        )""");
            }
            requireConsistentHistory(connection);
            for (RunMigrations.Migration migration : RunMigrations.all()) {
                if (appliedChecksum(connection, migration.version()) == null) apply(connection, migration);
            }
        }
    }

    /** Nothing is applied unless the recorded history is a checksum-true prefix of the known migrations. */
    private static void requireConsistentHistory(Connection connection) throws SQLException {
        Set<Integer> known = new LinkedHashSet<>();
        boolean missingSeen = false;
        for (RunMigrations.Migration migration : RunMigrations.all()) {
            known.add(migration.version());
            String applied = appliedChecksum(connection, migration.version());
            if (applied == null) {
                missingSeen = true;
            } else if (missingSeen) {
                throw new IllegalStateException("Migration history has a gap before V" + migration.version());
            } else if (!applied.equals(migration.checksum())) {
                throw new IllegalStateException("Migration checksum changed after application: V"
                        + migration.version() + " " + migration.description());
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT version FROM assigner_schema_version")) {
            while (rows.next()) {
                if (!known.contains(rows.getInt(1))) {
                    throw new IllegalStateException("Unknown migration V" + rows.getInt(1) + " is recorded; this build knows up to V"
                            + RunMigrations.latestVersion());
                }
            }
        }
    }

    private static String appliedChecksum(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT checksum FROM assigner_schema_version WHERE version = ?")) {
            statement.setInt(1, version);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        }
    }

    private static void apply(Connection connection, RunMigrations.Migration migration) throws SQLException {
        connection.setAutoCommit(false);
        try {
            try (Statement statement = connection.createStatement()) {
                for (String sql : migration.statements()) statement.executeUpdate(sql);
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO assigner_schema_version(version, description, checksum, applied_at) VALUES(?,?,?,?)")) {
                insert.setInt(1, migration.version());
                insert.setString(2, migration.description());
                insert.setString(3, migration.checksum());
                insert.setString(4, Instant.now().toString());
                insert.executeUpdate();
            }
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public int schemaVersion() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM assigner_schema_version")) {
            return row.next() ? row.getInt(1) : 0;
        }
    }

    public Verification verify() throws SQLException {
        try (Connection connection = connect()) {
            int version = schemaVersion();
            Set<String> tables = new LinkedHashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
                while (rows.next()) tables.add(rows.getString(1));
            }
            List<String> missing = RunMigrations.expectedTables().stream().filter(t -> !tables.contains(t)).toList();
            Map<String, String> indexes = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT name, tbl_name FROM sqlite_master WHERE type = 'index'")) {
                while (rows.next()) indexes.put(rows.getString(1), rows.getString(2));
            }
            List<String> missingIndexes = new ArrayList<>();
            RunMigrations.expectedIndexes().forEach((name, table) -> {
                if (!indexes.containsKey(name)) missingIndexes.add(name);
                else if (!indexes.get(name).equals(table)) missingIndexes.add(name + " (on " + indexes.get(name) + ", expected " + table + ")");
            });
            List<String> migrationProblems = migrationProblems(connection);
            List<String> crossFile = new ArrayList<>();
            for (String table : tables) {
                try (Statement statement = connection.createStatement();
                     ResultSet rows = statement.executeQuery("PRAGMA foreign_key_list(\"" + table.replace("\"", "\"\"") + "\")")) {
                    while (rows.next()) {
                        String parent = rows.getString("table");
                        if (!tables.contains(parent)) crossFile.add(table + " -> " + parent);
                    }
                }
            }
            List<String> fkErrors = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
                while (rows.next()) {
                    fkErrors.add(rows.getString(1) + " rowid=" + rows.getString(2) + " parent=" + rows.getString(3));
                }
            } catch (SQLException e) {
                fkErrors.add("foreign_key_check failed: " + e.getMessage());
            }
            String integrity;
            try (Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("PRAGMA integrity_check")) {
                integrity = row.next() ? row.getString(1) : "no result";
            }
            boolean valid = version == RunMigrations.latestVersion() && missing.isEmpty() && missingIndexes.isEmpty()
                    && migrationProblems.isEmpty() && crossFile.isEmpty() && fkErrors.isEmpty()
                    && "ok".equalsIgnoreCase(integrity);
            return new Verification(valid, version, RunMigrations.latestVersion(), integrity, missing, missingIndexes,
                    migrationProblems, crossFile, fkErrors);
        }
    }

    /** Every known migration must be recorded with its checksum, and no unknown one may be recorded. */
    private static List<String> migrationProblems(Connection connection) throws SQLException {
        List<String> problems = new ArrayList<>();
        Set<Integer> known = new LinkedHashSet<>();
        for (RunMigrations.Migration migration : RunMigrations.all()) {
            known.add(migration.version());
            String applied = appliedChecksum(connection, migration.version());
            if (applied == null) problems.add("V" + migration.version() + " is not recorded");
            else if (!applied.equals(migration.checksum())) problems.add("V" + migration.version() + " checksum differs");
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT version FROM assigner_schema_version")) {
            while (rows.next()) {
                if (!known.contains(rows.getInt(1))) problems.add("V" + rows.getInt(1) + " is recorded but unknown");
            }
        }
        return problems;
    }
}
