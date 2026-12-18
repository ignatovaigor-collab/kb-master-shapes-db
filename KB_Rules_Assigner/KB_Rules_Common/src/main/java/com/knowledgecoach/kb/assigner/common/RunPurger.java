package com.knowledgecoach.kb.assigner.common;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Purpose: deletes whole runs from the run database: run rows, model jobs, stored source rules, controls, references.
 * Place: used by the purge-runs command so a rerun or a clean-up leaves no earlier data behind.
 * Contract: selects runs by exact id or id prefix, never blank; one BEGIN IMMEDIATE transaction, keys checked first.
 * Verification: RunPurgerTest.
 */
public final class RunPurger {

    /** What was (or with dryRun would be) removed. */
    public record Result(int runs, int jobs, int proposals, int decisions, boolean dryRun) {}

    private RunPurger() {}

    /** Exactly one of runId and runPrefix is given. vacuum shrinks the file afterwards; it is skipped for a dry run. */
    public static Result purge(RunDatabase database, String runId, String runPrefix, boolean dryRun, boolean vacuum) throws SQLException {
        boolean byId = runId != null;
        if (byId == (runPrefix != null)) throw new IllegalArgumentException("Give exactly one of a run id and a run prefix");
        String text = byId ? runId : runPrefix;
        if (text.isBlank()) throw new IllegalArgumentException("The run id or prefix must not be blank");
        Result result;
        try (Connection c = database.connect()) {
            // A deferred transaction that reads first fails at once with SQLITE_BUSY when another run wrote meanwhile; BEGIN IMMEDIATE waits.
            try (Statement s = c.createStatement()) {
                s.execute("BEGIN IMMEDIATE");
                try {
                    result = purgeIn(c, byId, text, dryRun);
                    s.execute(dryRun ? "ROLLBACK" : "COMMIT");
                } catch (SQLException | RuntimeException e) {
                    try {
                        s.execute("ROLLBACK");
                    } catch (SQLException ignored) {
                        // The original error is the one to report.
                    }
                    throw e;
                }
            }
            if (vacuum && !dryRun) {
                try (Statement s = c.createStatement()) {
                    s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                    s.execute("VACUUM");
                }
            }
        }
        return result;
    }

    private static Result purgeIn(Connection c, boolean byId, String text, boolean dryRun) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA defer_foreign_keys = ON");
            s.execute("DROP TABLE IF EXISTS temp.purge_run");
            s.execute("DROP TABLE IF EXISTS temp.purge_job");
            s.execute("CREATE TEMP TABLE purge_run(id TEXT PRIMARY KEY)");
        }
        select(c, "run_inheritance", "inheritance_run_id", byId, text);
        select(c, "run_source_document", "inheritance_run_id", byId, text);
        select(c, "judgement_document", "run_id", byId, text);
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TEMP TABLE purge_job AS SELECT DISTINCT job_id FROM judgement_document WHERE run_id IN (SELECT id FROM purge_run)");
        }
        int runs = count(c, "SELECT COUNT(*) FROM purge_run");
        int jobs = count(c, "SELECT COUNT(*) FROM purge_job");
        int proposals = count(c, "SELECT COUNT(*) FROM run_rule_proposal WHERE inheritance_run_id IN (SELECT id FROM purge_run)");
        int decisions = count(c, """
                SELECT COUNT(*) FROM judgement_decision d JOIN judgement_document doc
                  ON doc.job_id = d.job_id AND doc.document_code = d.document_code AND doc.attempt = d.attempt
                 WHERE doc.run_id IN (SELECT id FROM purge_run)""");
        try (Statement s = c.createStatement()) {
            s.execute("DELETE FROM judgement_document WHERE run_id IN (SELECT id FROM purge_run)");
            s.execute("DELETE FROM judgement_job WHERE job_id IN (SELECT job_id FROM purge_job)"
                    + " AND NOT EXISTS (SELECT 1 FROM judgement_document d WHERE d.job_id = judgement_job.job_id)");
            s.execute("DELETE FROM run_source_control WHERE inheritance_run_id IN (SELECT id FROM purge_run)");
            s.execute("DELETE FROM run_foreign_reference WHERE inheritance_run_id IN (SELECT id FROM purge_run)");
            s.execute("DELETE FROM run_source_document WHERE inheritance_run_id IN (SELECT id FROM purge_run)");
            s.execute("DELETE FROM run_inheritance WHERE inheritance_run_id IN (SELECT id FROM purge_run)");
        }
        List<String> broken = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rows = s.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) broken.add(rows.getString(1) + " -> " + rows.getString(3));
        }
        if (!broken.isEmpty()) throw new IllegalStateException("The purge would leave foreign key errors, so nothing was deleted: " + broken);
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE temp.purge_run");
            s.execute("DROP TABLE temp.purge_job");
        }
        return new Result(runs, jobs, proposals, decisions, dryRun);
    }

    /** Adds the run ids of a table that equal the id or start with the prefix. */
    private static void select(Connection c, String table, String column, boolean byId, String text) throws SQLException {
        String condition = byId ? column + " = ?" : "substr(" + column + ", 1, length(?)) = ?";
        try (PreparedStatement p = c.prepareStatement("INSERT OR IGNORE INTO purge_run SELECT DISTINCT " + column + " FROM " + table
                + " WHERE " + column + " IS NOT NULL AND " + condition)) {
            p.setString(1, text);
            if (!byId) p.setString(2, text);
            p.executeUpdate();
        }
    }

    private static int count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getInt(1) : 0;
        }
    }
}
