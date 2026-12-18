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
 * Purpose: reads what the model may see of one KB parent: tables, controls, comments, HTML rows, columns and sections.
 * Place: the KB half of the Studio's JudgementPacketBuilder and ReferenceTableContextService (read-only connection).
 * Contract: bound to the build and parent document id (except formCodeOfObject); the HTML tree is read once.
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
        loadHtmlTree();
        HtmlNode container = htmlNodes.get(tbodyPk);
        long tablePk = container == null ? -1 : "html:table".equals(container.type()) ? container.pk() : container.parent();
        if (htmlTableOrder.contains(tablePk) && isOneByOne(tablePk)) row.set("tablesAround", tablesAround(tablePk));
        return row;
    }

    private static final int COLUMN_ROWS = 3;
    private static final int COLUMN_CONTROL_SCAN = 40;

    /**
     * A KB column (a col element, which carries no table or cell number): its 1-based position, the column count, and the
     * cells of that column in the first rows next to each row's first cell. Null for an object that is not a column.
     */
    ObjectNode htmlColumn(String canonicalId) throws Exception {
        long colPk;
        long parentPk;
        try (PreparedStatement s = db.prepareStatement(
                "SELECT object_pk, parent_object_pk, object_type FROM ref_document_object WHERE build_id=? AND document_id=? AND canonical_id=?")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            s.setString(3, canonicalId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !"html:col".equals(r.getString(3))) return null;
                colPk = r.getLong(1);
                parentPk = r.getLong(2);
            }
        }
        long tablePk = parentPk;
        try (PreparedStatement s = db.prepareStatement("SELECT object_type, parent_object_pk FROM ref_document_object WHERE build_id=? AND object_pk=?")) {
            s.setString(1, buildId);
            s.setLong(2, parentPk);
            try (ResultSet r = s.executeQuery()) {
                if (r.next() && "html:colgroup".equals(r.getString(1))) tablePk = r.getLong(2);
            }
        }
        List<Long> cols = new ArrayList<>(children(tablePk, "html:col"));
        for (long group : children(tablePk, "html:colgroup")) cols.addAll(children(group, "html:col"));
        int position = cols.indexOf(colPk) + 1;
        ObjectNode out = mapper.createObjectNode();
        out.put("thisColumn", position);
        out.put("columnsInTable", cols.size());
        List<Long> rows = tableRows(tablePk);
        out.put("rowsInTable", rows.size());
        ArrayNode sample = out.putArray("rows");
        ObjectNode firstControl = null;
        for (int n = 0; n < Math.min(rows.size(), COLUMN_CONTROL_SCAN) && (n < COLUMN_ROWS || firstControl == null); n++) {
            List<Long> cells = children(rows.get(n), "html:td");
            ObjectNode label = mapper.createObjectNode();
            ObjectNode cell = mapper.createObjectNode();
            if (!cells.isEmpty()) fillCell(label, cells.get(0));
            if (position >= 1 && position <= cells.size()) fillCell(cell, cells.get(position - 1));
            ObjectNode entry = n < COLUMN_ROWS ? sample.addObject() : mapper.createObjectNode();
            entry.put("row", n + 1);
            putTextOrNull(entry, "label", label);
            putTextOrNull(entry, "text", cell);
            if (cell.path("control").isObject()) entry.set("control", cell.path("control")); else entry.putNull("control");
            if (firstControl == null && cell.path("control").isObject()) firstControl = entry;
        }
        if (firstControl != null && firstControl.path("row").asInt() > COLUMN_ROWS) sample.add(firstControl);
        if (anchorless(sample)) out.set("tablesAround", tablesAround(tablePk));
        return out;
    }

    /** True when no sampled row gives a label, a text or a control: the column says nothing about its own meaning. */
    private static boolean anchorless(ArrayNode sample) {
        for (JsonNode row : sample) {
            if (!row.path("label").asText("").isBlank() || !row.path("text").asText("").isBlank() || row.path("control").isObject()) return false;
        }
        return true;
    }

    /**
     * The table's place among the document's HTML tables and the size and first row of the tables either side of it. A 1x1
     * table also gets its position in the run of consecutive 1x1 tables and the tables before and after that run.
     */
    private ObjectNode tablesAround(long tablePk) throws Exception {
        loadHtmlTree();
        int at = htmlTableOrder.indexOf(tablePk);
        ObjectNode out = mapper.createObjectNode();
        out.put("tablesInDocument", htmlTableOrder.size());
        if (at < 0) return out;
        out.put("tableNumber", at + 1);
        if (at > 0) out.set("previous", tableSummary(htmlTableOrder.get(at - 1)));
        if (at + 1 < htmlTableOrder.size()) out.set("next", tableSummary(htmlTableOrder.get(at + 1)));
        if (isOneByOne(tablePk)) {
            int start = at;
            int end = at;
            while (start > 0 && isOneByOne(htmlTableOrder.get(start - 1))) start--;
            while (end + 1 < htmlTableOrder.size() && isOneByOne(htmlTableOrder.get(end + 1))) end++;
            ObjectNode run = out.putObject("runOf1x1Tables");
            run.put("position", at - start + 1);
            run.put("length", end - start + 1);
            if (start > 0) run.set("tableBefore", tableSummary(htmlTableOrder.get(start - 1)));
            if (end + 1 < htmlTableOrder.size()) run.set("tableAfter", tableSummary(htmlTableOrder.get(end + 1)));
        }
        return out;
    }

    private final Map<Long, Boolean> oneByOne = new HashMap<>();

    private boolean isOneByOne(long tablePk) throws Exception {
        Boolean known = oneByOne.get(tablePk);
        if (known == null) {
            List<Long> rows = tableRows(tablePk);
            known = rows.size() == 1 && cellsOf(rows.get(0)).size() == 1;
            oneByOne.put(tablePk, known);
        }
        return known;
    }

    private ObjectNode tableSummary(long tablePk) throws Exception {
        List<Long> rows = tableRows(tablePk);
        int columns = 0;
        for (int n = 0; n < Math.min(rows.size(), 5); n++) columns = Math.max(columns, cellsOf(rows.get(n)).size());
        ObjectNode out = mapper.createObjectNode();
        out.put("rows", rows.size());
        out.put("cols", columns);
        ArrayNode first = out.putArray("firstRow");
        if (!rows.isEmpty()) {
            List<Long> cells = cellsOf(rows.get(0));
            for (int n = 0; n < Math.min(cells.size(), SECTION_CELLS); n++) first.add(textOf(cells.get(n), SECTION_TEXT));
        }
        return out;
    }

    private List<Long> cellsOf(long rowPk) throws Exception {
        loadHtmlTree();
        List<Long> out = new ArrayList<>();
        for (HtmlNode n : htmlChildren.getOrDefault(rowPk, List.of())) if ("html:td".equals(n.type()) || "html:th".equals(n.type())) out.add(n.pk());
        return out;
    }

    private String textOf(long pk, int cap) throws Exception {
        ObjectNode cell = mapper.createObjectNode();
        fillCell(cell, pk);
        return slice(cell.path("text").asText(""), cap);
    }

    private static final int SECTION_PARTS = 4;
    private static final int SECTION_CELLS = 6;
    private static final int SECTION_TEXT = 60;
    private Map<String, List<Long>> sectionParts;

    /** The HTML elements of the document that carry a section id (the attribute lists several, space separated), by id, in order. */
    private void loadSections() throws Exception {
        if (sectionParts != null) return;
        sectionParts = new HashMap<>();
        try (PreparedStatement s = db.prepareStatement("""
                SELECT object_pk, raw_object_json FROM ref_document_object
                WHERE build_id=? AND document_id=? AND object_type LIKE 'html:%' AND raw_object_json LIKE '%data-section-part-id%'
                ORDER BY sequence_index, object_pk""")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    String ids = mapper.readTree(r.getString(2)).path("attributes").path("data-section-part-id").asText("");
                    for (String id : ids.trim().split("\\s+")) {
                        if (id.isEmpty()) continue;
                        List<Long> list = sectionParts.computeIfAbsent(id, k -> new ArrayList<>());
                        if (!list.contains(r.getLong(1))) list.add(r.getLong(1));
                    }
                }
            }
        }
    }

    /**
     * A KB section target (a synthetic object with no text of its own): the paragraphs and tables that carry its id, in
     * document order, and the nearest text before the first of them. Null for an object that is not a section.
     */
    ObjectNode htmlSection(String canonicalId) throws Exception {
        if (canonicalId == null || !canonicalId.startsWith("section::")) return null;
        loadHtmlTree();
        loadSections();
        List<Long> parts = sectionParts.getOrDefault(canonicalId.substring("section::".length()), List.of());
        ObjectNode out = mapper.createObjectNode();
        out.put("elements", parts.size());
        ArrayNode shown = out.putArray("parts");
        for (long pk : parts) {
            if (shown.size() >= SECTION_PARTS) break;
            HtmlNode node = htmlNodes.get(pk);
            if (node == null) continue;
            ObjectNode part = mapper.createObjectNode();
            if ("html:table".equals(node.type())) {
                part.put("kind", "table");
                part.setAll(tableSummary(pk));
            } else {
                String text = textOf(pk, 200);
                if (text.isBlank()) continue;
                part.put("kind", node.type().substring("html:".length()));
                part.put("text", text);
            }
            shown.add(part);
        }
        HtmlNode first = parts.isEmpty() ? null : htmlNodes.get(parts.get(0));
        if (first != null) {
            List<HtmlNode> siblings = htmlChildren.getOrDefault(first.parent(), List.of());
            for (int n = siblings.indexOf(first) - 1, steps = 0; n >= 0 && steps < 5; n--, steps++) {
                String text = textOf(siblings.get(n).pk(), 150);
                if (text.isBlank()) continue;
                out.put("textBefore", text);
                break;
            }
        }
        return out;
    }

    private static void putTextOrNull(ObjectNode entry, String field, ObjectNode cell) {
        if (cell.path("text").isTextual()) entry.set(field, cell.path("text")); else entry.putNull(field);
    }

    /** The rows of a table in order: its head rows, then those of its first body; the table's own rows when it has neither. */
    private List<Long> tableRows(long tablePk) throws Exception {
        List<Long> rows = new ArrayList<>();
        List<Long> heads = children(tablePk, "html:thead");
        List<Long> bodies = children(tablePk, "html:tbody");
        if (!heads.isEmpty()) rows.addAll(children(heads.get(0), "html:tr"));
        if (!bodies.isEmpty()) rows.addAll(children(bodies.get(0), "html:tr"));
        if (heads.isEmpty() && bodies.isEmpty()) rows.addAll(children(tablePk, "html:tr"));
        return rows;
    }

    private record HtmlNode(long pk, long parent, String type, int sequence, String text) { }

    private Map<Long, HtmlNode> htmlNodes;
    private Map<Long, List<HtmlNode>> htmlChildren;
    private List<Long> htmlTableOrder;
    private Map<Long, long[]> htmlControlPk;
    private Map<Long, String> htmlControlType;

    /** The document's HTML objects and their first controls, read once: the parent column has no index, so per-object queries scan the build. */
    private void loadHtmlTree() throws Exception {
        if (htmlNodes != null) return;
        htmlNodes = new HashMap<>();
        htmlChildren = new HashMap<>();
        htmlTableOrder = new ArrayList<>();
        try (PreparedStatement s = db.prepareStatement("""
                SELECT object_pk, parent_object_pk, object_type, sequence_index, displayed_text FROM ref_document_object
                WHERE build_id=? AND document_id=? ORDER BY sequence_index, object_pk""")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getString(3) == null || !r.getString(3).startsWith("html:")) continue;
                    HtmlNode node = new HtmlNode(r.getLong(1), r.getLong(2), r.getString(3), r.getInt(4), r.getString(5));
                    htmlNodes.put(node.pk(), node);
                    htmlChildren.computeIfAbsent(node.parent(), k -> new ArrayList<>()).add(node);
                    if ("html:table".equals(node.type())) htmlTableOrder.add(node.pk());
                }
            }
        }
        htmlTableOrder.removeIf(this::insideAnotherTable);
        htmlControlPk = new HashMap<>();
        htmlControlType = new HashMap<>();
        try (PreparedStatement s = db.prepareStatement("""
                SELECT k.object_pk, k.control_type, k.control_pk FROM ref_input_control k
                JOIN ref_document_object o ON o.build_id=k.build_id AND o.object_pk=k.object_pk
                WHERE o.build_id=? AND o.document_id=? ORDER BY k.object_pk, k.control_pk""")) {
            s.setString(1, buildId);
            s.setLong(2, documentId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (htmlControlPk.containsKey(r.getLong(1))) continue;
                    htmlControlPk.put(r.getLong(1), new long[] {r.getLong(3)});
                    htmlControlType.put(r.getLong(1), r.getString(2));
                }
            }
        }
    }

    private boolean insideAnotherTable(long tablePk) {
        HtmlNode up = htmlNodes.get(htmlNodes.get(tablePk).parent());
        while (up != null) {
            if ("html:table".equals(up.type())) return true;
            up = htmlNodes.get(up.parent());
        }
        return false;
    }

    private List<Long> children(long parentPk, String type) throws Exception {
        loadHtmlTree();
        List<Long> out = new ArrayList<>();
        for (HtmlNode n : htmlChildren.getOrDefault(parentPk, List.of())) if (type.equals(n.type())) out.add(n.pk());
        return out;
    }

    private void fillCell(ObjectNode cell, long tdPk) throws Exception {
        loadHtmlTree();
        List<HtmlNode> below = new ArrayList<>();
        java.util.ArrayDeque<Long> pending = new java.util.ArrayDeque<>();
        pending.add(tdPk);
        while (!pending.isEmpty()) {
            long pk = pending.poll();
            HtmlNode self = htmlNodes.get(pk);
            if (self != null) below.add(self);
            for (HtmlNode child : htmlChildren.getOrDefault(pk, List.of())) pending.add(child.pk());
        }
        below.sort(java.util.Comparator.comparingInt(HtmlNode::sequence).thenComparingLong(HtmlNode::pk));
        List<String> text = new ArrayList<>();
        ObjectNode control = null;
        for (HtmlNode n : below) {
            if ("html:TextNode".equals(n.type()) && n.text() != null && !n.text().trim().isEmpty()) text.add(n.text());
            if (control == null && htmlControlPk.containsKey(n.pk())) control = shape(htmlControlType.get(n.pk()), htmlControlPk.get(n.pk())[0], false);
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
