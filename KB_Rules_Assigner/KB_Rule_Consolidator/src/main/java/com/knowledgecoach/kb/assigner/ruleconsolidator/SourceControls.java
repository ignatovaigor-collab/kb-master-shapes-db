package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: the KB drop-downs that markup entries copy, as HTML with an id placeholder, from the KB or a stored copy.
 * Place: the copy is kept in the run database (migration V7), so an export of a marked-up run needs no KB database.
 * Contract: the KB is read-only; a stored copy is never replaced; only drop-downs are read, with all options in order.
 * Verification: SourceControlsTest.
 */
public final class SourceControls {

    /** A cell of a KB table: table, row and cell numbers as the markup packets use them. */
    public record Ref(int table, int row, int cell) {}

    public static final String ID_PLACEHOLDER = "{{ID}}";

    /** Gives an export the drop-down HTML for the cells a run's markup copies; a cell it cannot give is absent. */
    @FunctionalInterface
    public interface Loader {
        Map<Ref, String> load(String runId, String buildId, long parentId, Collection<Ref> refs) throws Exception;
    }

    private SourceControls() {}

    /** The drop-down cells named by the usable SELECT entries of the result's markup section. */
    public static List<Ref> refs(JsonNode consolidated) {
        Set<Ref> out = new LinkedHashSet<>();
        for (JsonNode c : consolidated.path("markup").path("controls")) {
            JsonNode clone = c.path("cloneFrom");
            if (!"SELECT".equals(c.path("kind").asText()) || !clone.isObject()) continue;
            String reason = c.path("reason").asText("");
            if (!reason.isEmpty() && !"BELOW_POLICY".equals(reason)) continue;
            out.add(new Ref(clone.path("kbT").asInt(), clone.path("kbR").asInt(), clone.path("kbC").asInt()));
        }
        return new ArrayList<>(out);
    }

    /** The stored copy first; cells it lacks are read from the KB (when given and it holds the build) and stored. */
    public static Loader fromRunOrKb(RunDatabase run, KbDatabase kb, ObjectMapper mapper) {
        return (runId, buildId, parentId, refs) -> {
            Map<Ref, String> found = readRun(run, runId, refs);
            List<Ref> missing = new ArrayList<>();
            for (Ref ref : refs) if (!found.containsKey(ref)) missing.add(ref);
            if (missing.isEmpty() || kb == null || kb.builds().stream().noneMatch(b -> b.buildId().equals(buildId))) return found;
            Map<Ref, String> fresh = readKb(kb, mapper, buildId, parentId, missing);
            store(run, runId, fresh);
            found.putAll(fresh);
            return found;
        };
    }

    /** Stores the drop-downs the result's markup entries copy (the run's own copy). */
    public static void capture(RunDatabase run, KbDatabase kb, ObjectMapper mapper, JsonNode consolidated) throws Exception {
        JsonNode parent = consolidated.path("parentDocumentId");
        String buildId = consolidated.path("buildId").asText(null);
        List<Ref> refs = refs(consolidated);
        if (refs.isEmpty() || parent.isNull() || parent.isMissingNode() || buildId == null) return;
        fromRunOrKb(run, kb, mapper).load(consolidated.path("runId").asText(), buildId, parent.asLong(), refs);
    }

    private static Map<Ref, String> readKb(KbDatabase kb, ObjectMapper mapper, String buildId, long documentId, List<Ref> refs) throws Exception {
        Map<Ref, String> out = new HashMap<>();
        try (Connection connection = kb.connect()) {
            for (Ref ref : refs) {
                String html = readOne(connection, mapper, buildId, documentId, ref);
                if (html != null) out.put(ref, html);
            }
        }
        return out;
    }

    private static String readOne(Connection connection, ObjectMapper mapper, String buildId, long documentId, Ref ref) throws Exception {
        long controlPk;
        String type;
        String raw;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT k.control_pk, k.control_type, k.raw_control_json FROM ref_document_object c
                JOIN ref_document_object h ON h.build_id=c.build_id AND h.document_id=c.document_id
                     AND h.original_cms_id=c.original_cms_id AND h.source_layer='HTML'
                JOIN ref_input_control k ON k.build_id=h.build_id AND k.object_pk=h.object_pk
                WHERE c.build_id=? AND c.document_id=? AND c.source_layer='CANONICAL' AND c.object_type='table_cell'
                  AND c.table_ordinal=? AND c.row_ordinal=? AND c.cell_ordinal=?
                ORDER BY k.control_pk LIMIT 1""")) {
            statement.setString(1, buildId);
            statement.setLong(2, documentId);
            statement.setInt(3, ref.table());
            statement.setInt(4, ref.row());
            statement.setInt(5, ref.cell());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                controlPk = rows.getLong(1);
                type = rows.getString(2);
                raw = rows.getString(3);
            }
        }
        if (!"singleSelect".equalsIgnoreCase(type) && !"multiSelect".equalsIgnoreCase(type)) return null;
        StringBuilder html = new StringBuilder("<select");
        Iterator<Map.Entry<String, JsonNode>> attributes = mapper.readTree(raw).path("attributes").fields();
        while (attributes.hasNext()) {
            Map.Entry<String, JsonNode> attribute = attributes.next();
            if (!"id".equals(attribute.getKey())) html.append(' ').append(attribute.getKey()).append("=\"").append(escape(attribute.getValue().asText())).append('"');
        }
        html.append(" id=\"").append(ID_PLACEHOLDER).append("\">");
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT option_value, option_text FROM ref_input_option WHERE build_id=? AND control_pk=? ORDER BY option_position")) {
            statement.setString(1, buildId);
            statement.setLong(2, controlPk);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    html.append("<option value=\"").append(escape(rows.getString(1) == null ? "" : rows.getString(1))).append("\">")
                            .append(escape(rows.getString(2) == null ? "" : rows.getString(2))).append("</option>");
                }
            }
        }
        return html.append("</select>").toString();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static Map<Ref, String> readRun(RunDatabase run, String runId, Collection<Ref> refs) throws SQLException {
        Map<Ref, String> out = new HashMap<>();
        try (Connection connection = run.connect(); PreparedStatement statement = connection.prepareStatement(
                "SELECT kb_table, kb_row, kb_cell, control_html FROM run_source_control WHERE inheritance_run_id=?")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Ref ref = new Ref(rows.getInt(1), rows.getInt(2), rows.getInt(3));
                    if (refs.contains(ref)) out.put(ref, rows.getString(4));
                }
            }
        }
        return out;
    }

    private static void store(RunDatabase run, String runId, Map<Ref, String> controls) throws SQLException {
        if (controls.isEmpty()) return;
        try (Connection connection = run.connect()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT OR IGNORE INTO run_source_control(inheritance_run_id,kb_table,kb_row,kb_cell,control_html,captured_at) VALUES(?,?,?,?,?,?)")) {
                for (Map.Entry<Ref, String> e : controls.entrySet()) {
                    statement.setString(1, runId);
                    statement.setInt(2, e.getKey().table());
                    statement.setInt(3, e.getKey().row());
                    statement.setInt(4, e.getKey().cell());
                    statement.setString(5, e.getValue());
                    statement.setString(6, Instant.now().toString());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            connection.commit();
        }
    }
}
