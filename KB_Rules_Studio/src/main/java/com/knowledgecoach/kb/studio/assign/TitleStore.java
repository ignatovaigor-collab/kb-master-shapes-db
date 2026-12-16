package com.knowledgecoach.kb.studio.assign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

/**
 * Purpose: reads and writes title packages and their target documents (with the stage of each) in studio.db.
 * Place: used by TitleService and AssignService; the stage is the Studio's view, the results are in the run database.
 * Contract: a stage name is one of the values the table allows; reading a missing title or target gives null.
 * Verification: TitleServiceTest, AssignFlowTest.
 */
public final class TitleStore {

    /** One document of a prepared title: its code, the enriched JSON the assigner reads and its clean HTML, if found. */
    public record Target(String code, String enrichedPath, String htmlPath) {}

    private static final String TITLE = "SELECT title_id,name,source_path,status,message,documents,created_at,prepared_at FROM studio_title";
    private static final String TARGET = "SELECT title_id,code,enriched_path,html_path,stage,parent_mode,parent_form,run_id,message,updated_at FROM studio_target";

    private final StudioDatabase database;
    private final ObjectMapper mapper;

    public TitleStore(StudioDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    private static String now() {
        return Instant.now().toString();
    }

    public void createTitle(String id, String name, String sourcePath) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_title(title_id,name,source_path,status,created_at) VALUES(?,?,?,'PREPARING',?)")) {
            p.setString(1, id);
            p.setString(2, name);
            p.setString(3, sourcePath);
            p.setString(4, now());
            p.executeUpdate();
        }
    }

    /** Deletes a title and its targets; the run database and the folders are not touched here. */
    public void deleteTitle(String id) throws SQLException {
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of("DELETE FROM studio_dynamic_run WHERE title_id=?", "DELETE FROM studio_target WHERE title_id=?",
                        "DELETE FROM studio_title WHERE title_id=?")) {
                    try (PreparedStatement p = c.prepareStatement(sql)) {
                        p.setString(1, id);
                        p.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** Moves a title to PREPARING again for a new preparation run. */
    public boolean restartTitle(String id) throws SQLException {
        return update("UPDATE studio_title SET status='PREPARING', message=NULL WHERE title_id=? AND status<>'PREPARING'", id) == 1;
    }

    public void finishTitle(String id, String status, String message, int documents) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE studio_title SET status=?, message=?, documents=?, prepared_at=? WHERE title_id=?")) {
            p.setString(1, status);
            p.setString(2, message);
            p.setInt(3, documents);
            p.setString(4, now());
            p.setString(5, id);
            p.executeUpdate();
        }
    }

    /** Replaces the targets of a title; every target starts again at NEW. */
    public void replaceTargets(String titleId, List<Target> targets) throws SQLException {
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of("DELETE FROM studio_dynamic_run WHERE title_id=?", "DELETE FROM studio_target WHERE title_id=?")) {
                    try (PreparedStatement p = c.prepareStatement(sql)) {
                        p.setString(1, titleId);
                        p.executeUpdate();
                    }
                }
                try (PreparedStatement p = c.prepareStatement(
                        "INSERT INTO studio_target(title_id,code,enriched_path,html_path,updated_at) VALUES(?,?,?,?,?)")) {
                    for (Target t : targets) {
                        p.setString(1, titleId);
                        p.setString(2, t.code());
                        p.setString(3, t.enrichedPath());
                        p.setString(4, t.htmlPath());
                        p.setString(5, now());
                        p.addBatch();
                    }
                    p.executeBatch();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public ObjectNode title(String id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(TITLE + " WHERE title_id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? titleRow(r) : null;
            }
        }
    }

    public ArrayNode titles() throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(TITLE + " ORDER BY created_at DESC, title_id");
             ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(titleRow(r));
        }
        return out;
    }

    public ObjectNode target(String titleId, String code) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(TARGET + " WHERE title_id=? AND code=?")) {
            p.setString(1, titleId);
            p.setString(2, code);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return null;
                ObjectNode out = targetRow(r);
                out.set("dynamic", dynamicRows(c, titleId, code).get(code));
                return out;
            }
        }
    }

    public ArrayNode targets(String titleId) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(TARGET + " WHERE title_id=? ORDER BY code")) {
            p.setString(1, titleId);
            try (ResultSet r = p.executeQuery()) {
                java.util.Map<String, ObjectNode> dynamic = dynamicRows(c, titleId, null);
                while (r.next()) {
                    ObjectNode row = targetRow(r);
                    row.set("dynamic", dynamic.get(row.path("code").asText()));
                    out.add(row);
                }
            }
        }
        return out;
    }

    /** The run made with the Dynamic instructions, per code: {runId, state, message, snapshotId, updatedAt}; absent when there is none. */
    private java.util.Map<String, ObjectNode> dynamicRows(Connection c, String titleId, String code) throws SQLException {
        java.util.Map<String, ObjectNode> out = new java.util.HashMap<>();
        try (PreparedStatement p = c.prepareStatement("SELECT code,run_id,state,message,snapshot_id,updated_at FROM studio_dynamic_run WHERE title_id=?"
                + (code == null ? "" : " AND code=?"))) {
            p.setString(1, titleId);
            if (code != null) p.setString(2, code);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode row = mapper.createObjectNode();
                    row.put("runId", r.getString(2));
                    row.put("state", r.getString(3));
                    row.put("message", r.getString(4));
                    long snapshot = r.getLong(5);
                    if (r.wasNull()) row.putNull("snapshotId"); else row.put("snapshotId", snapshot);
                    row.put("updatedAt", r.getString(6));
                    out.put(r.getString(1), row);
                }
            }
        }
        return out;
    }

    /** Starts (or restarts) the Dynamic run record of a document: a new run id, ASSIGNING, and the instruction snapshot it uses. */
    public void startDynamicRun(String titleId, String code, String runId, long snapshotId) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_dynamic_run(title_id,code,run_id,state,message,snapshot_id,updated_at) VALUES(?,?,?,'ASSIGNING',NULL,?,?)"
                        + " ON CONFLICT(title_id,code) DO UPDATE SET run_id=excluded.run_id, state='ASSIGNING', message=NULL,"
                        + " snapshot_id=excluded.snapshot_id, updated_at=excluded.updated_at")) {
            p.setString(1, titleId);
            p.setString(2, code);
            p.setString(3, runId);
            p.setLong(4, snapshotId);
            p.setString(5, now());
            p.executeUpdate();
        }
    }

    /** Sets the state of the Dynamic run with that id (ASSIGNED or FAILED); another run's record is left alone. */
    public void finishDynamicRun(String titleId, String code, String runId, String state, String message) throws SQLException {
        update("UPDATE studio_dynamic_run SET state=?, message=?, updated_at=? WHERE title_id=? AND code=? AND run_id=?",
                state, message, now(), titleId, code, runId);
    }

    public void clearDynamicRun(String titleId, String code) throws SQLException {
        update("DELETE FROM studio_dynamic_run WHERE title_id=? AND code=?", titleId, code);
    }

    public void setStage(String titleId, String code, String stage, String message) throws SQLException {
        update("UPDATE studio_target SET stage=?, message=?, updated_at=? WHERE title_id=? AND code=?", stage, message, now(), titleId, code);
    }

    public void setParent(String titleId, String code, String mode, String form) throws SQLException {
        update("UPDATE studio_target SET parent_mode=?, parent_form=?, updated_at=? WHERE title_id=? AND code=?", mode, form, now(), titleId, code);
    }

    public void setRun(String titleId, String code, String runId) throws SQLException {
        update("UPDATE studio_target SET run_id=?, updated_at=? WHERE title_id=? AND code=?", runId, now(), titleId, code);
    }

    /** At startup nothing can still be running: a title still PREPARING or a target still ASSIGNING was cut off by a stop. */
    public void markInterrupted() throws SQLException {
        update("UPDATE studio_title SET status='FAILED', message='The Studio stopped during preparation', prepared_at=? WHERE status='PREPARING'", now());
        update("UPDATE studio_target SET stage='FAILED', message='The Studio stopped during the assignment', updated_at=? WHERE stage='ASSIGNING'", now());
        update("UPDATE studio_dynamic_run SET state='FAILED', message='The Studio stopped during the assignment', updated_at=? WHERE state='ASSIGNING'", now());
    }

    private ObjectNode titleRow(ResultSet r) throws SQLException {
        ObjectNode out = mapper.createObjectNode();
        out.put("titleId", r.getString(1));
        out.put("name", r.getString(2));
        out.put("sourcePath", r.getString(3));
        out.put("status", r.getString(4));
        out.put("message", r.getString(5));
        out.put("documents", r.getInt(6));
        out.put("createdAt", r.getString(7));
        out.put("preparedAt", r.getString(8));
        return out;
    }

    private ObjectNode targetRow(ResultSet r) throws SQLException {
        ObjectNode out = mapper.createObjectNode();
        out.put("titleId", r.getString(1));
        out.put("code", r.getString(2));
        out.put("enrichedPath", r.getString(3));
        out.put("htmlPath", r.getString(4));
        out.put("stage", r.getString(5));
        out.put("parentMode", r.getString(6));
        out.put("parentForm", r.getString(7));
        out.put("runId", r.getString(8));
        out.put("message", r.getString(9));
        out.put("updatedAt", r.getString(10));
        return out;
    }

    private int update(String sql, String... values) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) p.setString(i + 1, values[i]);
            return p.executeUpdate();
        }
    }
}
