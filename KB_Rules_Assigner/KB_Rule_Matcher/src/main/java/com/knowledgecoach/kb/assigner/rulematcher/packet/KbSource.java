package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder.CELL_CAP;
import static com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder.cap;
import static com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder.norm;
import static com.knowledgecoach.kb.assigner.rulematcher.packet.PacketBuilder.slice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Purpose: reads what the model may see of one KB parent document: tables, controls, comments, HTML rows, row levels.
 * Place: the KB half of the Studio's JudgementPacketBuilder and ReferenceTableContextService (read-only connection).
 * Contract: queries are bound to the build and the parent's document id, except formCodeOfObject (any document).
 * Verification: PacketBuilderTest, KbTableMarkupTest.
 */
final class KbSource {
    private static final Pattern BLANKS = Pattern.compile("[\\s\\u00A0\\u200B\\uFEFF]+");
    private static final int MAX_CELL_CHARS = 1500;

    private final Connection db;
    private final String buildId;
    private final long documentId;
    private final ObjectMapper mapper;
    private static final int MARKUP_OPTIONS = 6;

    private Map<String, ObjectNode> cellControls, htmlControls, markupControls;
    private Map<Integer, Map<Integer, int[]>> hierarchy;
    private Map<String, List<ObjectNode>> commentsByObject;
    private Map<String, String> parentOf;

    KbSource(Connection db, String buildId, long documentId, ObjectMapper mapper) {
        this.db = db;
        this.buildId = buildId;
        this.documentId = documentId;
        this.mapper = mapper;
    }

    /** The form code of the KB document that holds an object of this build, or null; used for references into another form. */
    String formCodeOfObject(long objectPk) throws Exception {
        try (PreparedStatement s = db.prepareStatement("""
                SELECT d.form_code FROM ref_document_object o
                JOIN ref_document d ON d.build_id=o.build_id AND d.document_id=o.document_id
                WHERE o.build_id=? AND o.object_pk=?""")) {
            s.setString(1, buildId);
            s.setLong(2, objectPk);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    /** The visible tables numbered by the KB's canonical ordinals; a cell's text is the text of its paragraphs. */
    Map<Integer, List<List<String>>> tables(java.util.Set<Integer> wanted) throws Exception {
        TreeMap<Integer, TreeMap<Integer, TreeMap<Integer, StringBuilder>>> tables = new TreeMap<>();
        String sql = """
                SELECT table_ordinal,row_ordinal,cell_ordinal,object_type,
                       COALESCE(NULLIF(displayed_text,''),normalized_text,'')
                FROM ref_document_object
                WHERE build_id=? AND document_id=? AND source_layer='CANONICAL'
                  AND object_type IN ('table_cell','paragraph')
                  AND table_ordinal IS NOT NULL AND row_ordinal IS NOT NULL AND cell_ordinal IS NOT NULL
                ORDER BY table_ordinal,row_ordinal,cell_ordinal,sequence_index,object_pk""";
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            statement.setString(1, buildId);
            statement.setLong(2, documentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    StringBuilder text = tables.computeIfAbsent(rows.getInt(1), key -> new TreeMap<>())
                            .computeIfAbsent(rows.getInt(2), key -> new TreeMap<>())
                            .computeIfAbsent(rows.getInt(3), key -> new StringBuilder());
                    if (!"paragraph".equals(rows.getString(4))) continue;
                    String paragraph = BLANKS.matcher(rows.getString(5)).replaceAll(" ").trim();
                    if (paragraph.isEmpty()) continue;
                    if (text.length() > 0) text.append(' ');
                    text.append(paragraph);
                }
            }
        }
        List<List<List<String>>> visible = new ArrayList<>();
        int lastTable = tables.isEmpty() ? 0 : tables.lastKey();
        for (int table = 1; table <= lastTable; table++) {
            TreeMap<Integer, TreeMap<Integer, StringBuilder>> rows = tables.get(table);
            List<List<String>> rowTexts = new ArrayList<>();
            int lastRow = rows == null || rows.isEmpty() ? 0 : rows.lastKey();
            for (int row = 1; row <= lastRow; row++) {
                TreeMap<Integer, StringBuilder> cells = rows.get(row);
                List<String> cellTexts = new ArrayList<>();
                int lastCell = cells == null || cells.isEmpty() ? 0 : cells.lastKey();
                for (int cell = 1; cell <= lastCell; cell++) {
                    StringBuilder text = cells.get(cell);
                    String value = text == null ? "" : text.toString();
                    cellTexts.add(value.length() <= MAX_CELL_CHARS ? value : value.substring(0, MAX_CELL_CHARS) + "…");
                }
                rowTexts.add(cellTexts);
            }
            visible.add(rowTexts);
        }
        Map<Integer, List<List<String>>> out = new HashMap<>();
        for (int t : wanted) {
            if (t < 1 || t > visible.size()) {
                out.put(t, List.of());
                continue;
            }
            List<List<String>> source = visible.get(t - 1);
            int columns = source.stream().mapToInt(List::size).max().orElse(0);
            List<List<String>> rows = new ArrayList<>();
            for (List<String> row : source) {
                List<String> cells = new ArrayList<>();
                for (String cell : row) cells.add(cap(cell, CELL_CAP));
                while (cells.size() < columns) cells.add("");
                rows.add(cells);
            }
            out.put(t, rows);
        }
        return out;
    }

    private ObjectNode shape(String type, long controlPk, boolean marker) throws Exception {
        ObjectNode o = mapper.createObjectNode();
        o.put("type", type);
        List<String> options = new ArrayList<>();
        try (PreparedStatement s = db.prepareStatement(
                "SELECT option_text FROM ref_input_option WHERE build_id=? AND control_pk=? ORDER BY option_position")) {
            s.setString(1, buildId);
            s.setLong(2, controlPk);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) options.add(norm(r.getString(1)));
            }
        }
        if (!options.isEmpty()) {
            ArrayNode a = o.putArray("options");
            for (int i = 0; i < Math.min(14, options.size()); i++) a.add(slice(options.get(i), 60));
            if (marker && options.size() > 14) a.add("…");
        }
        return o;
    }

    ObjectNode controlForCell(int t, int r, int c) throws Exception {
        if (cellControls == null) {
            cellControls = new HashMap<>();
            String sql = """
                    SELECT c.table_ordinal, c.row_ordinal, c.cell_ordinal, k.control_type, k.control_pk FROM ref_document_object c
                    JOIN ref_document_object h ON h.build_id=c.build_id AND h.document_id=c.document_id
                         AND h.original_cms_id=c.original_cms_id AND h.source_layer='HTML'
                    JOIN ref_input_control k ON k.build_id=h.build_id AND k.object_pk=h.object_pk
                    WHERE c.build_id=? AND c.document_id=? AND c.source_layer='CANONICAL' AND c.object_type='table_cell'
                    ORDER BY c.object_pk, k.control_pk""";
            try (PreparedStatement s = db.prepareStatement(sql)) {
                s.setString(1, buildId);
                s.setLong(2, documentId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getInt(3);
                        if (!cellControls.containsKey(key)) cellControls.put(key, shape(rs.getString(4), rs.getLong(5), true));
                    }
                }
            }
        }
        return cellControls.get(t + ":" + r + ":" + c);
    }

    ObjectNode controlForHtmlObject(String canonicalId) throws Exception {
        if (htmlControls == null) {
            htmlControls = new HashMap<>();
            String sql = """
                    SELECT o.canonical_id, k.control_type, k.control_pk FROM ref_document_object o
                    JOIN ref_input_control k ON k.build_id=o.build_id AND k.object_pk=o.object_pk
                    WHERE o.build_id=? AND o.document_id=? ORDER BY o.object_pk, k.control_pk""";
            try (PreparedStatement s = db.prepareStatement(sql)) {
                s.setString(1, buildId);
                s.setLong(2, documentId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        if (!htmlControls.containsKey(rs.getString(1))) htmlControls.put(rs.getString(1), shape(rs.getString(2), rs.getLong(3), true));
                    }
                }
            }
        }
        return htmlControls.get(canonicalId);
    }

    List<ObjectNode> comments(String sourceId) throws Exception {
        if (commentsByObject == null) loadComments();
        List<JsonNode> merged = new ArrayList<>();
        for (String key : new String[] {sourceId, parentOf.get(sourceId)}) {
            if (key == null) continue;
            for (ObjectNode c : commentsByObject.getOrDefault(key, List.of())) if (!merged.contains(c)) merged.add(c);
        }
        List<ObjectNode> out = new ArrayList<>();
        for (int i = 0; i < Math.min(2, merged.size()); i++) {
            JsonNode c = merged.get(i);
            ObjectNode o = mapper.createObjectNode();
            if (c.path("functional_type").isNull() || c.path("functional_type").isMissingNode()) o.putNull("type");
            else o.put("type", c.path("functional_type").asText());
            o.put("text", slice(norm(c.path("text").asText()), 320));
            String strategy = c.path("match_strategy").asText(null);
            if (!c.path("matched_rule_name").asText("").isEmpty() && strategy != null && !"no_match".equals(strategy)) {
                o.put("matchedRule", c.path("matched_rule_name").asText());
            }
            out.add(o);
        }
        return out;
    }

    private void loadComments() throws Exception {
        commentsByObject = new HashMap<>();
        parentOf = new HashMap<>();
        try (PreparedStatement s = db.prepareStatement("""
                SELECT o.canonical_id, p.canonical_id FROM ref_document_object o
                JOIN ref_document_object p ON p.build_id=o.build_id AND p.object_pk=o.parent_object_pk
                WHERE o.build_id=? AND o.document_id=? AND o.source_layer='CANONICAL' AND p.source_layer='CANONICAL'
                  AND o.canonical_id IS NOT NULL AND p.canonical_id IS NOT NULL""")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) parentOf.put(r.getString(1), r.getString(2));
            }
        }
        try (PreparedStatement s = db.prepareStatement(
                "SELECT raw_comment_json FROM ref_comment WHERE build_id=? AND document_id=? ORDER BY comment_pk")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) addComment((ObjectNode) mapper.readTree(r.getString(1)));
            }
        }
    }

    private void addComment(ObjectNode c) {
        for (JsonNode a : c.path("anchors")) {
            for (String field : new String[] {"cell_id", "row_id"}) {
                String id = a.path(field).asText(null);
                if (id == null || id.isEmpty() || c.path("text").asText("").isEmpty()) continue;
                List<ObjectNode> list = commentsByObject.computeIfAbsent(id, k -> new ArrayList<>());
                if (!list.contains(c)) list.add(c);
            }
        }
    }

    ObjectNode htmlRow(String canonicalId) throws Exception {
        long trPk;
        try (PreparedStatement s = db.prepareStatement(
                "SELECT object_pk, parent_object_pk, object_type FROM ref_document_object WHERE build_id=? AND document_id=? AND canonical_id=?")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            s.setString(3, canonicalId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !"html:td".equals(r.getString(3))) return null;
                trPk = r.getLong(2);
            }
        }
        List<long[]> tds = new ArrayList<>();
        List<String> tdIds = new ArrayList<>();
        try (PreparedStatement s = db.prepareStatement(
                "SELECT object_pk, canonical_id FROM ref_document_object WHERE build_id=? AND parent_object_pk=? AND object_type='html:td' ORDER BY sequence_index")) {
            s.setString(1, buildId);
            s.setLong(2, trPk);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    tds.add(new long[] {r.getLong(1)});
                    tdIds.add(r.getString(2));
                }
            }
        }
        ObjectNode row = mapper.createObjectNode();
        ArrayNode cells = mapper.createArrayNode();
        Integer thisColumn = null;
        for (int n = 1; n <= tds.size(); n++) {
            ObjectNode cell = cells.addObject();
            cell.put("column", n);
            fillCell(cell, tds.get(n - 1)[0]);
            if (tdIds.get(n - 1).equals(canonicalId)) thisColumn = n;
        }
        if (thisColumn == null) row.putNull("thisCellColumn"); else row.put("thisCellColumn", thisColumn);
        row.set("cells", cells);
        long tbodyPk;
        try (PreparedStatement s = db.prepareStatement("SELECT parent_object_pk FROM ref_document_object WHERE build_id=? AND object_pk=?")) {
            s.setString(1, buildId);
            s.setLong(2, trPk);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return row;
                tbodyPk = r.getLong(1);
            }
        }
        String trId = null;
        try (PreparedStatement s = db.prepareStatement("SELECT canonical_id FROM ref_document_object WHERE build_id=? AND object_pk=?")) {
            s.setString(1, buildId);
            s.setLong(2, trPk);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) trId = r.getString(1);
            }
        }
        List<String> siblings = new ArrayList<>();
        try (PreparedStatement s = db.prepareStatement(
                "SELECT canonical_id FROM ref_document_object WHERE build_id=? AND parent_object_pk=? AND object_type='html:tr' ORDER BY sequence_index")) {
            s.setString(1, buildId);
            s.setLong(2, tbodyPk);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) siblings.add(r.getString(1));
            }
        }
        int index = siblings.indexOf(trId);
        if (index >= 0) {
            row.put("rowInTable", index + 1);
            row.put("rowsInTable", siblings.size());
        }
        return row;
    }

    private void fillCell(ObjectNode cell, long tdPk) throws Exception {
        String sql = """
                WITH RECURSIVE d(pk) AS (SELECT ? UNION ALL SELECT o.object_pk FROM ref_document_object o JOIN d ON o.parent_object_pk=d.pk
                                          WHERE o.build_id=?)
                SELECT o.object_pk, o.object_type, o.displayed_text FROM ref_document_object o JOIN d ON o.object_pk=d.pk
                WHERE o.build_id=? ORDER BY o.sequence_index""";
        List<String> text = new ArrayList<>();
        ObjectNode control = null;
        try (PreparedStatement s = db.prepareStatement(sql)) {
            s.setLong(1, tdPk);
            s.setString(2, buildId);
            s.setString(3, buildId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if ("html:TextNode".equals(r.getString(2)) && r.getString(3) != null && !r.getString(3).trim().isEmpty()) text.add(r.getString(3));
                    if (control == null) {
                        try (PreparedStatement k = db.prepareStatement(
                                "SELECT control_type, control_pk FROM ref_input_control WHERE build_id=? AND object_pk=?")) {
                            k.setString(1, buildId);
                            k.setLong(2, r.getLong(1));
                            try (ResultSet kr = k.executeQuery()) {
                                if (kr.next()) control = shape(kr.getString(1), kr.getLong(2), false);
                            }
                        }
                    }
                }
            }
        }
        cell.put("text", slice(norm(String.join(" ", text)), 300));
        if (control == null) cell.putNull("control"); else cell.set("control", control);
    }

    /** The markup kind of a KB control type with the attributes of its element (the type alone cannot tell currency from a plain number). */
    static String markupKind(String controlType, JsonNode attributes) {
        return switch (controlType.toLowerCase(java.util.Locale.ROOT)) {
            case "text" -> "TEXT";
            case "signoff" -> "SIGNOFF";
            case "date" -> "DATE";
            case "singleselect", "multiselect" -> "SELECT";
            case "target" -> attributes.has("data-drill-down") ? "TARGET_DRILL" : "TARGET";
            case "number" -> switch (attributes.path("data-type").asText("")) {
                case "currency" -> "NUMBER_CURRENCY";
                case "percentage" -> "NUMBER_PERCENTAGE";
                default -> "NUMBER";
            };
            default -> controlType.toUpperCase(java.util.Locale.ROOT);
        };
    }

    /** The first control of a KB cell for the markup pass: its kind, whether it takes several choices, and some options. */
    ObjectNode markupControlForCell(int t, int r, int c) throws Exception {
        if (markupControls == null) {
            markupControls = new HashMap<>();
            String sql = """
                    SELECT c.table_ordinal, c.row_ordinal, c.cell_ordinal, k.control_type, k.control_pk, k.raw_control_json
                    FROM ref_document_object c
                    JOIN ref_document_object h ON h.build_id=c.build_id AND h.document_id=c.document_id
                         AND h.original_cms_id=c.original_cms_id AND h.source_layer='HTML'
                    JOIN ref_input_control k ON k.build_id=h.build_id AND k.object_pk=h.object_pk
                    WHERE c.build_id=? AND c.document_id=? AND c.source_layer='CANONICAL' AND c.object_type='table_cell'
                    ORDER BY c.object_pk, k.control_pk""";
            try (PreparedStatement s = db.prepareStatement(sql)) {
                s.setString(1, buildId);
                s.setLong(2, documentId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getInt(3);
                        if (markupControls.containsKey(key)) continue;
                        JsonNode attributes = mapper.readTree(rs.getString(6)).path("attributes");
                        String kind = markupKind(rs.getString(4), attributes);
                        ObjectNode control = mapper.createObjectNode();
                        control.put("kind", kind);
                        if ("SELECT".equals(kind)) {
                            control.put("multiple", attributes.has("data-multiple") || "multiSelect".equalsIgnoreCase(rs.getString(4)));
                            JsonNode options = shape(rs.getString(4), rs.getLong(5), false).path("options");
                            ArrayNode shown = control.putArray("options");
                            for (int i = 0; i < Math.min(MARKUP_OPTIONS, options.size()); i++) shown.add(options.get(i));
                        }
                        markupControls.put(key, control);
                    }
                }
            }
        }
        return markupControls.get(t + ":" + r + ":" + c);
    }

    /**
     * The child rows of KB table t: row number to {level, parentR}. A row whose parent is not an earlier row of the same
     * table counts as top-level, because the target could not be given a parent that does not exist there. The level is
     * the depth of the resolved parent chain (a child of a top-level row is 1), so it always agrees with the parents.
     */
    Map<Integer, int[]> rowHierarchy(int t) throws Exception {
        if (hierarchy == null) {
            hierarchy = new HashMap<>();
            Map<String, int[]> rowOfCmsId = new HashMap<>();
            try (PreparedStatement s = db.prepareStatement("""
                    SELECT original_cms_id, table_ordinal, row_ordinal FROM ref_document_object
                    WHERE build_id=? AND document_id=? AND source_layer='CANONICAL' AND object_type='table_row'
                      AND original_cms_id IS NOT NULL""")) {
                s.setString(1, buildId);
                s.setLong(2, documentId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) rowOfCmsId.put(rs.getString(1), new int[] {rs.getInt(2), rs.getInt(3)});
                }
            }
            Map<Integer, Map<Integer, Integer>> parentRow = new TreeMap<>();
            try (PreparedStatement s = db.prepareStatement("""
                    SELECT c.table_ordinal, c.row_ordinal, a.attribute_value
                    FROM ref_document_object c
                    JOIN ref_document_object h ON h.build_id=c.build_id AND h.document_id=c.document_id
                         AND h.original_cms_id=c.original_cms_id AND h.source_layer='HTML' AND h.object_type='html:tr'
                    JOIN ref_object_attribute a ON a.build_id=h.build_id AND a.object_pk=h.object_pk
                         AND a.attribute_name='data-row-parent'
                    WHERE c.build_id=? AND c.document_id=? AND c.source_layer='CANONICAL' AND c.object_type='table_row'""")) {
                s.setString(1, buildId);
                s.setLong(2, documentId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        int[] parent = rs.getString(3) == null ? null : rowOfCmsId.get(rs.getString(3));
                        if (parent == null || parent[0] != rs.getInt(1) || parent[1] >= rs.getInt(2)) continue;
                        parentRow.computeIfAbsent(rs.getInt(1), k -> new TreeMap<>()).put(rs.getInt(2), parent[1]);
                    }
                }
            }
            for (Map.Entry<Integer, Map<Integer, Integer>> table : parentRow.entrySet()) {
                Map<Integer, int[]> rows = new TreeMap<>();
                for (Map.Entry<Integer, Integer> row : table.getValue().entrySet()) {
                    int level = 1;
                    for (Integer up = table.getValue().get(row.getValue()); up != null; up = table.getValue().get(up)) level++;
                    rows.put(row.getKey(), new int[] {level, row.getValue()});
                }
                hierarchy.put(table.getKey(), rows);
            }
        }
        return hierarchy.getOrDefault(t, Map.of());
    }
}
