package com.knowledgecoach.kb.studio.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/**
 * Purpose: reads and writes job records and job log lines in studio.db.
 * Place: used by JobRunner to move a job through its states and by the HTTP API to list it and read its log.
 * Contract: a state change applies only from the state it expects, so a cancelled job never starts or finishes again.
 * Verification: JobRunnerTest.
 */
public final class JobStore {

    private static final int MAX_LINE = 2_000;
    private static final int MAX_MESSAGE = 1_000;

    private final StudioDatabase database;
    private final ObjectMapper mapper;

    public JobStore(StudioDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static String cut(String text, int max) {
        return text == null ? null : text.length() <= max ? text : text.substring(0, max) + "...";
    }

    public String create(String kind, String title) throws SQLException {
        String id = "job-" + UUID.randomUUID().toString().substring(0, 12);
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_job(job_id,kind,title,status,created_at) VALUES(?,?,?,'QUEUED',?)")) {
            p.setString(1, id);
            p.setString(2, kind);
            p.setString(3, cut(title, MAX_MESSAGE));
            p.setString(4, now());
            p.executeUpdate();
        }
        return id;
    }

    /** QUEUED to RUNNING; false when the job is no longer queued (for example cancelled). */
    public boolean start(String id) throws SQLException {
        return update("UPDATE studio_job SET status='RUNNING', started_at=? WHERE job_id=? AND status='QUEUED'", now(), id) == 1;
    }

    /** RUNNING to a final state; a null message keeps the last progress message. */
    public void finish(String id, String status, String message) throws SQLException {
        update("UPDATE studio_job SET status=?, message=COALESCE(?, message), finished_at=? WHERE job_id=? AND status='RUNNING'",
                status, cut(message, MAX_MESSAGE), now(), id);
    }

    public void progress(String id, int done, int total, String message) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE studio_job SET progress_done=?, progress_total=?, message=COALESCE(?, message) WHERE job_id=? AND status='RUNNING'")) {
            p.setInt(1, done);
            p.setInt(2, total);
            p.setString(3, cut(message, MAX_MESSAGE));
            p.setString(4, id);
            p.executeUpdate();
        }
    }

    /** A queued job is cancelled at once; a running one only gets the request and must stop itself. Returns the status. */
    public String requestCancel(String id) throws SQLException {
        if (update("UPDATE studio_job SET status='CANCELLED', cancel_requested=1, finished_at=? WHERE job_id=? AND status='QUEUED'", now(), id) == 1) {
            return "CANCELLED";
        }
        update("UPDATE studio_job SET cancel_requested=1 WHERE job_id=? AND status='RUNNING'", id);
        ObjectNode job = get(id);
        return job == null ? null : job.path("status").asText();
    }

    public boolean cancelRequested(String id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("SELECT cancel_requested FROM studio_job WHERE job_id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() && r.getInt(1) == 1;
            }
        }
    }

    /** At startup nothing can still be running, so jobs left QUEUED or RUNNING were cut off by a stop. */
    public int markInterrupted() throws SQLException {
        return update("UPDATE studio_job SET status='INTERRUPTED', message=COALESCE(message,'The Studio stopped while this job was open'), finished_at=? "
                + "WHERE status IN ('QUEUED','RUNNING')", now());
    }

    /** Deletes the jobs of these kinds that have ended, with their log lines; a queued or running job is never touched. */
    public int deleteFinished(java.util.List<String> kinds) throws SQLException {
        if (kinds.isEmpty()) return 0;
        String marks = String.join(",", java.util.Collections.nCopies(kinds.size(), "?"));
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "DELETE FROM studio_job WHERE kind IN (" + marks + ") AND status IN ('DONE','FAILED','CANCELLED','INTERRUPTED')")) {
            for (int i = 0; i < kinds.size(); i++) p.setString(i + 1, kinds.get(i));
            return p.executeUpdate();
        }
    }

    public void log(String id, int seq, String line) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO studio_job_log(job_id,seq,at,line) VALUES(?,?,?,?)")) {
            p.setString(1, id);
            p.setInt(2, seq);
            p.setString(3, now());
            p.setString(4, cut(line, MAX_LINE));
            p.executeUpdate();
        }
    }

    public ObjectNode get(String id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(SELECT + " WHERE job_id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? row(r) : null;
            }
        }
    }

    /** Newest first. */
    public ArrayNode list(int limit) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(SELECT + " ORDER BY created_at DESC, job_id LIMIT ?")) {
            p.setInt(1, Math.max(1, Math.min(limit, 500)));
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(row(r));
            }
        }
        return out;
    }

    /** Log lines with a sequence number above after, oldest first. */
    public ArrayNode lines(String id, int after, int limit) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT seq,at,line FROM studio_job_log WHERE job_id=? AND seq>? ORDER BY seq LIMIT ?")) {
            p.setString(1, id);
            p.setInt(2, after);
            p.setInt(3, Math.max(1, Math.min(limit, 1_000)));
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode line = out.addObject();
                    line.put("seq", r.getInt(1));
                    line.put("at", r.getString(2));
                    line.put("line", r.getString(3));
                }
            }
        }
        return out;
    }

    private static final String SELECT = "SELECT job_id,kind,title,status,progress_done,progress_total,message,cancel_requested,created_at,started_at,finished_at FROM studio_job";

    private ObjectNode row(ResultSet r) throws SQLException {
        ObjectNode job = mapper.createObjectNode();
        job.put("jobId", r.getString(1));
        job.put("kind", r.getString(2));
        job.put("title", r.getString(3));
        job.put("status", r.getString(4));
        job.put("progressDone", r.getInt(5));
        job.put("progressTotal", r.getInt(6));
        job.put("message", r.getString(7));
        job.put("cancelRequested", r.getInt(8) == 1);
        job.put("createdAt", r.getString(9));
        job.put("startedAt", r.getString(10));
        job.put("finishedAt", r.getString(11));
        return job;
    }

    private int update(String sql, String... values) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) p.setString(i + 1, values[i]);
            return p.executeUpdate();
        }
    }
}
