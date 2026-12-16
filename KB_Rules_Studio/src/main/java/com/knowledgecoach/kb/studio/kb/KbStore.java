package com.knowledgecoach.kb.studio.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * Purpose: reads and writes the Knowledge Base pipelines (one per new KB build), their steps and one setting.
 * Place: used by KbPipelineService and KbSelection; the files of a pipeline live in the work folder, not here.
 * Contract: a step row exists only once the step was started; a missing pipeline reads as null.
 * Verification: KbFlowTest.
 */
public final class KbStore {

    private final StudioDatabase database;
    private final ObjectMapper mapper;

    public KbStore(StudioDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    private static String now() {
        return Instant.now().toString();
    }

    public void create(String id, String label, ArrayNode packages) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_kb_pipeline(pipeline_id,label,packages,created_at) VALUES(?,?,?,?)")) {
            p.setString(1, id);
            p.setString(2, label);
            p.setString(3, packages.toString());
            p.setString(4, now());
            p.executeUpdate();
        }
    }

    public ObjectNode pipeline(String id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT pipeline_id,label,packages,created_at FROM studio_kb_pipeline WHERE pipeline_id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? row(r) : null;
            }
        } catch (java.io.IOException e) {
            throw new SQLException("Unreadable package list of " + id, e);
        }
    }

    public ArrayNode pipelines() throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT pipeline_id,label,packages,created_at FROM studio_kb_pipeline ORDER BY created_at DESC, pipeline_id");
             ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(row(r));
        } catch (java.io.IOException e) {
            throw new SQLException("Unreadable package list", e);
        }
        return out;
    }

    private ObjectNode row(ResultSet r) throws SQLException, java.io.IOException {
        ObjectNode out = mapper.createObjectNode();
        out.put("pipelineId", r.getString(1));
        out.put("label", r.getString(2));
        out.set("packages", mapper.readTree(r.getString(3)));
        out.put("createdAt", r.getString(4));
        return out;
    }

    /** The started steps of a pipeline, keyed by step name, in the order they ran. */
    public ObjectNode steps(String id) throws SQLException {
        ObjectNode out = mapper.createObjectNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT step,status,job_id,message,started_at,finished_at FROM studio_kb_step WHERE pipeline_id=? ORDER BY started_at, rowid")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode step = out.putObject(r.getString(1));
                    step.put("status", r.getString(2));
                    step.put("jobId", r.getString(3));
                    step.put("message", r.getString(4));
                    step.put("startedAt", r.getString(5));
                    step.put("finishedAt", r.getString(6));
                }
            }
        }
        return out;
    }

    /** Starts a step again from scratch: the old row, if any, is replaced. */
    public void startStep(String id, String step, String jobId) throws SQLException {
        update("INSERT OR REPLACE INTO studio_kb_step(pipeline_id,step,status,job_id,started_at) VALUES(?,?,'RUNNING',?,?)", id, step, jobId, now());
    }

    public void finishStep(String id, String step, String status, String message) throws SQLException {
        update("UPDATE studio_kb_step SET status=?, message=?, finished_at=? WHERE pipeline_id=? AND step=?", status, message, now(), id, step);
    }

    public void setStepJob(String id, String step, String jobId) throws SQLException {
        update("UPDATE studio_kb_step SET job_id=? WHERE pipeline_id=? AND step=?", jobId, id, step);
    }

    public void setPackages(String id, ArrayNode packages) throws SQLException {
        update("UPDATE studio_kb_pipeline SET packages=? WHERE pipeline_id=?", packages.toString(), id);
    }

    public void delete(String id) throws SQLException {
        update("DELETE FROM studio_kb_pipeline WHERE pipeline_id=?", id);
    }

    /** At startup nothing can still be running: a step still RUNNING was cut off by a stop. */
    public void markInterrupted() throws SQLException {
        update("UPDATE studio_kb_step SET status='FAILED', message='The Studio stopped during this step', finished_at=? WHERE status='RUNNING'", now());
    }

    public String setting(String name) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("SELECT value FROM studio_setting WHERE name=?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    public void setSetting(String name, String value) throws SQLException {
        if (value == null) update("DELETE FROM studio_setting WHERE name=?", name);
        else update("INSERT OR REPLACE INTO studio_setting(name,value) VALUES(?,?)", name, value);
    }

    private void update(String sql, String... values) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) p.setString(i + 1, values[i]);
            p.executeUpdate();
        }
    }
}
