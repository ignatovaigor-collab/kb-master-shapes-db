package com.knowledgecoach.kb.studio.instructions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;

/**
 * Purpose: keeps the versions of the maintained prompts and rule cards, the active choice, the audit log and snapshots.
 * Place: used by InstructionService; the tables are in studio.db (migration 4).
 * Contract: versions are never changed or deleted; activating moves a pointer; the audit log can be cleared.
 * Verification: InstructionsFlowTest.
 */
public final class InstructionStore {

    private final StudioDatabase database;
    private final ObjectMapper mapper;

    public InstructionStore(StudioDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    private static String now() {
        return Instant.now().toString();
    }

    /** Adds the next version of an item; it is not active until activate() says so. */
    public synchronized long addVersion(String kind, String key, String body, String examples, String sha256, String author, String reason)
            throws SQLException {
        try (Connection c = database.connect()) {
            int next;
            try (PreparedStatement p = c.prepareStatement("SELECT COALESCE(MAX(version_no),0)+1 FROM studio_instruction_version WHERE kind=? AND item_key=?")) {
                p.setString(1, kind);
                p.setString(2, key);
                try (ResultSet r = p.executeQuery()) {
                    next = r.next() ? r.getInt(1) : 1;
                }
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO studio_instruction_version(kind,item_key,version_no,body,examples,sha256,author,reason,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                p.setString(1, kind);
                p.setString(2, key);
                p.setInt(3, next);
                p.setString(4, body);
                p.setString(5, examples);
                p.setString(6, sha256);
                p.setString(7, author);
                p.setString(8, reason);
                p.setString(9, now());
                p.executeUpdate();
                try (ResultSet keys = p.getGeneratedKeys()) {
                    keys.next();
                    return keys.getLong(1);
                }
            }
        }
    }

    public synchronized void setActive(String kind, String key, long versionId, String author) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO studio_instruction_active(kind,item_key,version_id,activated_by,activated_at) VALUES(?,?,?,?,?)")) {
            p.setString(1, kind);
            p.setString(2, key);
            p.setLong(3, versionId);
            p.setString(4, author);
            p.setString(5, now());
            p.executeUpdate();
        }
    }

    /** Removes the active choice of an item that had none before; used to undo a bulk activation that failed its check. */
    public synchronized void clearActive(String kind, String key) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("DELETE FROM studio_instruction_active WHERE kind=? AND item_key=?")) {
            p.setString(1, kind);
            p.setString(2, key);
            p.executeUpdate();
        }
    }

    public void audit(String author, String action, String kind, String key, Long versionId, String reason) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_instruction_audit(at,author,action,kind,item_key,version_id,reason) VALUES(?,?,?,?,?,?,?)")) {
            p.setString(1, now());
            p.setString(2, author);
            p.setString(3, action);
            p.setString(4, kind);
            p.setString(5, key);
            if (versionId == null) p.setNull(6, java.sql.Types.INTEGER); else p.setLong(6, versionId);
            p.setString(7, reason);
            p.executeUpdate();
        }
    }

    /** One version with its text, or null. */
    public ObjectNode version(long versionId) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT version_id,kind,item_key,version_no,body,examples,sha256,author,reason,created_at FROM studio_instruction_version WHERE version_id=?")) {
            p.setLong(1, versionId);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? row(r, true) : null;
            }
        }
    }

    /** The versions of an item, newest first, without their texts. */
    public ArrayNode versions(String kind, String key) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT version_id,kind,item_key,version_no,body,examples,sha256,author,reason,created_at FROM studio_instruction_version"
                        + " WHERE kind=? AND item_key=? ORDER BY version_no DESC")) {
            p.setString(1, kind);
            p.setString(2, key);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(row(r, false));
            }
        }
        return out;
    }

    /** The active version of an item with its text, or null. */
    public ObjectNode active(String kind, String key) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT v.version_id,v.kind,v.item_key,v.version_no,v.body,v.examples,v.sha256,v.author,v.reason,v.created_at,a.activated_by,a.activated_at"
                        + " FROM studio_instruction_active a JOIN studio_instruction_version v ON v.version_id=a.version_id WHERE a.kind=? AND a.item_key=?")) {
            p.setString(1, kind);
            p.setString(2, key);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return null;
                ObjectNode out = row(r, true);
                out.put("activatedBy", r.getString(11));
                out.put("activatedAt", r.getString(12));
                return out;
            }
        }
    }

    /** Every item of a kind that has a version: key, active version number, how many versions, and the latest edit. */
    public ArrayNode items(String kind) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT v.item_key, COUNT(*), MAX(v.created_at), MAX(CASE WHEN v.examples IS NOT NULL AND v.examples<>'' THEN 1 ELSE 0 END),
                       (SELECT x.version_no FROM studio_instruction_active a JOIN studio_instruction_version x ON x.version_id=a.version_id
                         WHERE a.kind=v.kind AND a.item_key=v.item_key),
                       (SELECT CASE WHEN x.examples IS NOT NULL AND x.examples<>'' THEN 1 ELSE 0 END FROM studio_instruction_active a
                         JOIN studio_instruction_version x ON x.version_id=a.version_id WHERE a.kind=v.kind AND a.item_key=v.item_key)
                FROM studio_instruction_version v WHERE v.kind=? GROUP BY v.item_key ORDER BY v.item_key""")) {
            p.setString(1, kind);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode o = out.addObject();
                    o.put("key", r.getString(1));
                    o.put("versions", r.getInt(2));
                    o.put("lastEditAt", r.getString(3));
                    o.put("hasExamples", r.getInt(6) == 1);
                    int active = r.getInt(5);
                    if (r.wasNull()) o.putNull("activeVersionNo"); else o.put("activeVersionNo", active);
                }
            }
        }
        return out;
    }

    public ArrayNode audit(String kind, String key, int limit) throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        String where = (kind == null ? "" : " WHERE kind=?" + (key == null ? "" : " AND item_key=?"));
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT audit_id,at,author,action,kind,item_key,version_id,reason FROM studio_instruction_audit" + where + " ORDER BY audit_id DESC LIMIT ?")) {
            int i = 1;
            if (kind != null) p.setString(i++, kind);
            if (kind != null && key != null) p.setString(i++, key);
            p.setInt(i, Math.max(1, Math.min(limit, 500)));
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode o = out.addObject();
                    o.put("auditId", r.getLong(1));
                    o.put("at", r.getString(2));
                    o.put("author", r.getString(3));
                    o.put("action", r.getString(4));
                    o.put("kind", r.getString(5));
                    o.put("key", r.getString(6));
                    long version = r.getLong(7);
                    if (r.wasNull()) o.putNull("versionId"); else o.put("versionId", version);
                    o.put("reason", r.getString(8));
                }
            }
        }
        return out;
    }

    /** Removes every audit entry; the versions and the active choice are not touched. Returns how many entries went. */
    public synchronized int clearAudit() throws SQLException {
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            return s.executeUpdate("DELETE FROM studio_instruction_audit");
        }
    }

    /** The id of the snapshot with this content hash, or -1. */
    public long snapshotByHash(String sha256) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("SELECT snapshot_id FROM studio_instruction_snapshot WHERE content_sha256=?")) {
            p.setString(1, sha256);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getLong(1) : -1;
            }
        }
    }

    public long addSnapshot(String sha256, ObjectNode manifest) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO studio_instruction_snapshot(content_sha256,manifest_json,created_at) VALUES(?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            p.setString(1, sha256);
            p.setString(2, manifest.toString());
            p.setString(3, now());
            p.executeUpdate();
            try (ResultSet keys = p.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    public void deleteSnapshot(long id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("DELETE FROM studio_instruction_snapshot WHERE snapshot_id=?")) {
            p.setLong(1, id);
            p.executeUpdate();
        }
    }

    /** The manifest of a snapshot, or null. */
    public ObjectNode snapshot(long id) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT snapshot_id,manifest_json,created_at FROM studio_instruction_snapshot WHERE snapshot_id=?")) {
            p.setLong(1, id);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return null;
                ObjectNode out = (ObjectNode) mapper.readTree(r.getString(2));
                out.put("snapshotId", r.getLong(1));
                out.put("createdAt", r.getString(3));
                return out;
            } catch (java.io.IOException e) {
                throw new SQLException("Unreadable snapshot " + id, e);
            }
        }
    }

    private ObjectNode row(ResultSet r, boolean withText) throws SQLException {
        ObjectNode o = mapper.createObjectNode();
        o.put("versionId", r.getLong(1));
        o.put("kind", r.getString(2));
        o.put("key", r.getString(3));
        o.put("versionNo", r.getInt(4));
        if (withText) {
            o.put("body", r.getString(5));
            o.put("examples", r.getString(6));
        } else {
            o.put("chars", r.getString(5).length());
            String examples = r.getString(6);
            o.put("hasExamples", examples != null && !examples.isBlank());
        }
        o.put("sha256", r.getString(7));
        o.put("author", r.getString(8));
        o.put("reason", r.getString(9));
        o.put("createdAt", r.getString(10));
        return o;
    }
}
