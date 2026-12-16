package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Purpose: the target document as the model sees it: visible HTML table grids with capped cell text, and its comments.
 * Place: the target half of the Studio's JudgementPacketBuilder; reads the prepared enriched JSON, not the answer key.
 * Contract: table, row and cell numbers follow the visible HTML order; a comment is located by its anchor cell or row.
 * Verification: PacketBuilderTest.
 */
final class TargetView {
    private static final Pattern BLANKS = Pattern.compile("[\\s\\u00A0\\u200B\\uFEFF]+");

    final List<List<List<String>>> grids = new ArrayList<>();
    /** Enriched object id to its visible position: {T}, {T, R} or {T, R, C}; objects outside the visible tables are absent. */
    final Map<String, int[]> positions = new HashMap<>();
    ArrayNode comments;
    /** Per table, "customizable" when the enriched table carries data-table-update, else "standard"; index T-1. */
    final List<String> tableKinds = new ArrayList<>();
    /** Table number to row number to the enriched row type (header, answer); rows without a type are absent. */
    final Map<Integer, Map<Integer, String>> rowTypes = new TreeMap<>();

    private static final class N {
        String id, tag, parent, value, cmsId, rowType;
        boolean tableUpdate;
        int order;
    }

    static TargetView load(Path enrichedFile, ObjectMapper mapper) throws Exception {
        JsonNode enriched = mapper.readTree(enrichedFile.toFile());
        Map<String, N> nodes = new LinkedHashMap<>();
        Map<String, List<N>> children = new HashMap<>();
        for (JsonNode o : enriched.path("html_objects")) {
            String id = o.path("id").asText("");
            if (id.isEmpty()) continue;
            N n = new N();
            n.id = id;
            String tag = o.path("tag").asText("");
            n.tag = (tag.isEmpty() ? o.path("node_name").asText("") : tag).toLowerCase();
            n.parent = o.path("parent_id").isNull() || o.path("parent_id").isMissingNode() ? null : o.path("parent_id").asText();
            n.order = o.path("document_order").asInt(1 << 30);
            n.value = o.path("node_value").isNull() || o.path("node_value").isMissingNode() ? null : o.path("node_value").asText();
            n.cmsId = o.path("attributes").path("id").asText(null);
            n.tableUpdate = o.path("attributes").has("data-table-update");
            n.rowType = o.path("attributes").path("data-row-type").asText("");
            nodes.put(id, n);
            if (n.parent != null) children.computeIfAbsent(n.parent, k -> new ArrayList<>()).add(n);
        }
        Comparator<N> byOrder = Comparator.<N>comparingInt(n -> n.order).thenComparing(n -> n.id);
        children.values().forEach(l -> l.sort(byOrder));

        Map<String, List<N>> rowsByTable = new HashMap<>(), cellsByRow = new HashMap<>();
        for (N n : nodes.values()) {
            if ("tr".equals(n.tag)) {
                String t = nearest(n, nodes, "table");
                if (t != null) rowsByTable.computeIfAbsent(t, k -> new ArrayList<>()).add(n);
            } else if ("td".equals(n.tag) || "th".equals(n.tag)) {
                String r = nearest(n, nodes, "tr");
                if (r != null) cellsByRow.computeIfAbsent(r, k -> new ArrayList<>()).add(n);
            }
        }
        List<N> tables = new ArrayList<>();
        for (N n : nodes.values()) {
            if ("table".equals(n.tag) && (n.parent == null || nearest(nodes.get(n.parent), nodes, "table") == null)) tables.add(n);
        }
        tables.sort(byOrder);

        TargetView target = new TargetView();
        Map<String, int[]> cellPos = new HashMap<>(), rowPos = new HashMap<>(), tablePos = new HashMap<>();
        for (int ti = 1; ti <= tables.size(); ti++) {
            tablePos.put(tables.get(ti - 1).id, new int[] {ti});
            target.tableKinds.add(tables.get(ti - 1).tableUpdate ? "customizable" : "standard");
            List<List<String>> rows = new ArrayList<>();
            List<N> trs = new ArrayList<>(rowsByTable.getOrDefault(tables.get(ti - 1).id, List.of()));
            trs.sort(byOrder);
            for (int ri = 1; ri <= trs.size(); ri++) {
                N tr = trs.get(ri - 1);
                rowPos.put(tr.id, new int[] {ti, ri});
                if (!tr.rowType.isEmpty()) target.rowTypes.computeIfAbsent(ti, k -> new TreeMap<>()).put(ri, tr.rowType);
                List<N> tds = new ArrayList<>(cellsByRow.getOrDefault(tr.id, List.of()));
                tds.sort(byOrder);
                List<String> texts = new ArrayList<>();
                for (int ci = 1; ci <= tds.size(); ci++) {
                    cellPos.put(tds.get(ci - 1).id, new int[] {ti, ri, ci});
                    List<String> parts = new ArrayList<>();
                    collect(tds.get(ci - 1).id, children, parts);
                    texts.add(PacketBuilder.cap(BLANKS.matcher(String.join(" ", parts)).replaceAll(" ").trim(), PacketBuilder.CELL_CAP));
                }
                rows.add(texts);
            }
            target.grids.add(rows);
        }

        Map<String, String> cmsToHtml = new HashMap<>();
        for (N n : nodes.values()) if (n.cmsId != null && !n.cmsId.isEmpty()) cmsToHtml.put(n.cmsId, n.id);
        Map<String, String> objectCms = new HashMap<>();
        for (JsonNode o : enriched.path("objects")) objectCms.put(o.path("id").asText(), o.path("html_enrichment").path("cms_id").asText(null));
        for (Map.Entry<String, String> e : objectCms.entrySet()) {
            String html = e.getValue() == null ? null : cmsToHtml.get(e.getValue());
            int[] at = html == null ? null : cellPos.containsKey(html) ? cellPos.get(html) : rowPos.containsKey(html) ? rowPos.get(html) : tablePos.get(html);
            if (at != null) target.positions.put(e.getKey(), at);
        }
        target.comments = mapper.createArrayNode();
        for (JsonNode c : enriched.path("comments")) {
            ObjectNode loc = null;
            for (JsonNode a : c.path("anchors")) {
                String cell = a.path("cell_id").asText(null), row = a.path("row_id").asText(null);
                String cellHtml = cell == null ? null : cmsToHtml.get(objectCms.get(cell));
                String rowHtml = row == null ? null : cmsToHtml.get(objectCms.get(row));
                if (cell != null && cellHtml != null && cellPos.containsKey(cellHtml)) {
                    int[] p = cellPos.get(cellHtml);
                    loc = mapper.createObjectNode();
                    loc.put("T", p[0]);
                    loc.put("R", p[1]);
                    loc.put("C", p[2]);
                    break;
                }
                if (row != null && rowHtml != null && rowPos.containsKey(rowHtml)) {
                    int[] p = rowPos.get(rowHtml);
                    loc = mapper.createObjectNode();
                    loc.put("T", p[0]);
                    loc.put("R", p[1]);
                    break;
                }
            }
            ObjectNode o = target.comments.addObject();
            if (loc == null) o.putNull("at"); else o.set("at", loc);
            o.put("type", c.path("functional_type").asText(null));
            o.put("text", PacketBuilder.cap(c.path("text").asText(""), 600));
            JsonNode first = c.path("anchors").path(0);
            String selected = first.path("selected_text").asText("");
            o.put("anchoredText", PacketBuilder.cap(selected, 120));
        }
        return target;
    }

    private static String nearest(N start, Map<String, N> nodes, String tag) {
        N n = start;
        Set<String> seen = new LinkedHashSet<>();
        while (n != null && seen.add(n.id)) {
            if (tag.equals(n.tag)) return n.id;
            n = n.parent == null ? null : nodes.get(n.parent);
        }
        return null;
    }

    private static void collect(String root, Map<String, List<N>> children, List<String> out) {
        for (N c : children.getOrDefault(root, List.of())) {
            if ("script".equals(c.tag) || "style".equals(c.tag)) continue;
            if (c.value != null && !c.value.trim().isEmpty()) out.add(c.value);
            collect(c.id, children, out);
        }
    }
}
