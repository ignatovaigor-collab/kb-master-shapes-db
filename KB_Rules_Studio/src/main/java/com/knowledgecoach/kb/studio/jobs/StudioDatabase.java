package com.knowledgecoach.kb.studio.jobs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

/**
 * Purpose: the Studio's own small SQLite file (studio.db): jobs and logs, titles, KB pipelines, instruction versions.
 * Place: lives in the work folder, apart from the KB (read-only) and the assigner's run database.
 * Contract: open() creates or migrates it; a newer schema version than this code knows is refused.
 * Verification: JobRunnerTest.
 */
public final class StudioDatabase {

    private static final int BUSY_TIMEOUT_MILLIS = 30_000;
    private static final List<List<String>> MIGRATIONS = List.of(List.of(
            """
            CREATE TABLE studio_job (
                job_id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('QUEUED','RUNNING','DONE','FAILED','CANCELLED','INTERRUPTED')),
                progress_done INTEGER NOT NULL DEFAULT 0,
                progress_total INTEGER NOT NULL DEFAULT 0,
                message TEXT,
                cancel_requested INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                started_at TEXT,
                finished_at TEXT
            )""",
            """
            CREATE TABLE studio_job_log (
                job_id TEXT NOT NULL REFERENCES studio_job(job_id) ON DELETE CASCADE,
                seq INTEGER NOT NULL,
                at TEXT NOT NULL,
                line TEXT NOT NULL,
                PRIMARY KEY (job_id, seq)
            )""",
            "CREATE INDEX ix_studio_job_created ON studio_job(created_at)"),
            List.of(
            """
            CREATE TABLE studio_title (
                title_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                source_path TEXT NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('PREPARING','READY','FAILED')),
                message TEXT,
                documents INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                prepared_at TEXT
            )""",
            """
            CREATE TABLE studio_target (
                title_id TEXT NOT NULL REFERENCES studio_title(title_id) ON DELETE CASCADE,
                code TEXT NOT NULL,
                enriched_path TEXT NOT NULL,
                html_path TEXT,
                stage TEXT NOT NULL DEFAULT 'NEW' CHECK (stage IN
                    ('NEW','PARENT_RANKED','PARENT_CONFIRMED','NO_VALID_PARENT','ASSIGNING','ASSIGNED','FAILED')),
                parent_mode TEXT,
                parent_form TEXT,
                run_id TEXT,
                message TEXT,
                updated_at TEXT,
                PRIMARY KEY (title_id, code)
            )"""),
            List.of(
            """
            CREATE TABLE studio_kb_pipeline (
                pipeline_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                packages TEXT NOT NULL,
                created_at TEXT NOT NULL
            )""",
            """
            CREATE TABLE studio_kb_step (
                pipeline_id TEXT NOT NULL REFERENCES studio_kb_pipeline(pipeline_id) ON DELETE CASCADE,
                step TEXT NOT NULL CHECK (step IN ('PROCESS','SHAPES','REBUILD','VERIFY','VALIDATE','CHECK','PUBLISH')),
                status TEXT NOT NULL CHECK (status IN ('RUNNING','DONE','FAILED')),
                job_id TEXT,
                message TEXT,
                started_at TEXT NOT NULL,
                finished_at TEXT,
                PRIMARY KEY (pipeline_id, step)
            )""",
            """
            CREATE TABLE studio_setting (
                name TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )"""),
            List.of(
            """
            CREATE TABLE studio_instruction_version (
                version_id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL CHECK (kind IN ('PROMPT','CARD')),
                item_key TEXT NOT NULL,
                version_no INTEGER NOT NULL,
                body TEXT NOT NULL,
                examples TEXT,
                sha256 TEXT NOT NULL,
                author TEXT NOT NULL,
                reason TEXT NOT NULL,
                created_at TEXT NOT NULL,
                UNIQUE (kind, item_key, version_no)
            )""",
            """
            CREATE TABLE studio_instruction_active (
                kind TEXT NOT NULL,
                item_key TEXT NOT NULL,
                version_id INTEGER NOT NULL REFERENCES studio_instruction_version(version_id),
                activated_by TEXT NOT NULL,
                activated_at TEXT NOT NULL,
                PRIMARY KEY (kind, item_key)
            )""",
            """
            CREATE TABLE studio_instruction_audit (
                audit_id INTEGER PRIMARY KEY AUTOINCREMENT,
                at TEXT NOT NULL,
                author TEXT NOT NULL,
                action TEXT NOT NULL CHECK (action IN ('IMPORT','CREATE','ACTIVATE')),
                kind TEXT,
                item_key TEXT,
                version_id INTEGER,
                reason TEXT
            )""",
            """
            CREATE TABLE studio_instruction_snapshot (
                snapshot_id INTEGER PRIMARY KEY AUTOINCREMENT,
                content_sha256 TEXT NOT NULL UNIQUE,
                manifest_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            )""",
            """
            CREATE TABLE studio_dynamic_run (
                title_id TEXT NOT NULL REFERENCES studio_title(title_id) ON DELETE CASCADE,
                code TEXT NOT NULL,
                run_id TEXT,
                state TEXT NOT NULL CHECK (state IN ('ASSIGNING','ASSIGNED','FAILED')),
                message TEXT,
                snapshot_id INTEGER REFERENCES studio_instruction_snapshot(snapshot_id),
                updated_at TEXT,
                PRIMARY KEY (title_id, code)
            )"""));

    private final Path file;

    private StudioDatabase(Path file) {
        this.file = file;
    }

    public static StudioDatabase open(Path databaseFile) throws SQLException {
        Path path = databaseFile.toAbsolutePath().normalize();
        try {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
        } catch (IOException e) {
            throw new SQLException("Cannot create the folder of " + path, e);
        }
        StudioDatabase database = new StudioDatabase(path);
        database.migrate();
        return database;
    }

    public Path file() {
        return file;
    }

    public Connection connect() throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MILLIS);
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA foreign_keys = ON");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    private void migrate() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS studio_schema_version (version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL)");
            int current;
            try (ResultSet r = s.executeQuery("SELECT COALESCE(MAX(version), 0) FROM studio_schema_version")) {
                current = r.next() ? r.getInt(1) : 0;
            }
            if (current > MIGRATIONS.size()) {
                throw new IllegalStateException("studio.db has schema version " + current + ", this build knows " + MIGRATIONS.size());
            }
            for (int version = current + 1; version <= MIGRATIONS.size(); version++) {
                c.setAutoCommit(false);
                try {
                    for (String sql : MIGRATIONS.get(version - 1)) s.execute(sql);
                    try (PreparedStatement insert = c.prepareStatement("INSERT INTO studio_schema_version(version, applied_at) VALUES (?, ?)")) {
                        insert.setInt(1, version);
                        insert.setString(2, Instant.now().toString());
                        insert.executeUpdate();
                    }
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            }
        }
    }
}
