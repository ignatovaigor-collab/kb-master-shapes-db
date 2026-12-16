package com.knowledgecoach.kb.assigner.common;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.sqlite.SQLiteConfig;

/**
 * Purpose: the only, read-only door to a KB reference database built by KB_Master_Shapes_Creator.
 * Place: every stage reads the KB through this class; run results go to {@link RunDatabase}, never to the KB.
 * Contract: open() rejects a missing file or an unsupported schema version; every connection refuses writes.
 * Verification: KbDatabaseTest.
 */
public final class KbDatabase {

    /** KB schema versions the stages were written for (migrations V1..V11 of the shapes creator). */
    public static final int MIN_SCHEMA_VERSION = 11;
    public static final int MAX_SCHEMA_VERSION = 11;
    private static final int BUSY_TIMEOUT_MILLIS = 60_000;

    /** One row of ref_build. A VALIDATING build may only be used for shadow runs. */
    public record BuildInfo(String buildId, String status, String createdAt, boolean active, String sourceManifestSha256) {
        public boolean shadowOnly() {
            return "VALIDATING".equals(status);
        }

        public boolean usable() {
            return "VALIDATING".equals(status) || "PUBLISHED".equals(status);
        }
    }

    private final Path file;
    private final int schemaVersion;

    private KbDatabase(Path file, int schemaVersion) {
        this.file = file;
        this.schemaVersion = schemaVersion;
    }

    public static KbDatabase open(Path databaseFile) throws SQLException {
        Path path = databaseFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("KB database not found: " + path);
        int version;
        try (Connection connection = connect(path); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
            version = row.next() ? row.getInt(1) : 0;
        }
        if (version < MIN_SCHEMA_VERSION || version > MAX_SCHEMA_VERSION) {
            throw new IllegalStateException("Unsupported KB schema version " + version + " in " + path
                    + "; supported " + MIN_SCHEMA_VERSION + ".." + MAX_SCHEMA_VERSION);
        }
        return new KbDatabase(path, version);
    }

    /** A new read-only connection; the caller closes it. */
    public Connection connect() throws SQLException {
        return connect(file);
    }

    private static Connection connect(Path path) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path, config.toProperties());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MILLIS);
            statement.execute("PRAGMA query_only = ON");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    public Path file() {
        return file;
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public List<BuildInfo> builds() throws SQLException {
        List<BuildInfo> builds = new ArrayList<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT build_id, status, created_at, active_flag, source_manifest_sha256
                     FROM ref_build ORDER BY created_at, build_id""")) {
            while (rows.next()) {
                builds.add(new BuildInfo(rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getInt(4) == 1, rows.getString(5)));
            }
        }
        return builds;
    }

    /**
     * The named build, or, for a null or blank id, the only usable build. Throws when the id is unknown, when
     * several builds qualify, or when the build is neither VALIDATING nor PUBLISHED.
     */
    public BuildInfo requireBuild(String buildId) throws SQLException {
        List<BuildInfo> all = builds();
        BuildInfo chosen;
        if (buildId == null || buildId.isBlank()) {
            List<BuildInfo> usable = all.stream().filter(BuildInfo::usable).toList();
            if (usable.size() != 1) {
                throw new IllegalArgumentException("Name the build with --build; " + usable.size()
                        + " usable build(s) in " + file + ": " + usable.stream().map(BuildInfo::buildId).toList());
            }
            chosen = usable.get(0);
        } else {
            chosen = all.stream().filter(b -> b.buildId().equals(buildId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown build " + buildId + " in " + file));
        }
        if (!chosen.usable()) {
            throw new IllegalStateException("Build " + chosen.buildId() + " has status " + chosen.status()
                    + "; only VALIDATING (shadow runs) and PUBLISHED builds can be used");
        }
        return chosen;
    }
}
