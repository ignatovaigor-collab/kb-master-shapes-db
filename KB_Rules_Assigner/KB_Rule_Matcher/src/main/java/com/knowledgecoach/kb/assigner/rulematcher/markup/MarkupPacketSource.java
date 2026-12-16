package com.knowledgecoach.kb.assigner.rulematcher.markup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Purpose: builds the markup packets: per target table with placed rules, windows of rows plus KB tables to learn from.
 * Place: the packet() of pass 4; one chunk is one window of one table, so it is never split.
 * Contract: no engine result or answer key; only placed tables; judging starts at row 1 unless row 1 is a typed header.
 * Verification: MarkupPacketSourceTest.
 */
public final class MarkupPacketSource implements PacketSource {

    /** The KB table with markup for a KB table number (see KbTableMarkup). */
    public interface KbTables {
        ObjectNode table(int kbT) throws Exception;
    }

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final int CONTEXT_CELL_CAP = 60;

    private final TargetFacts target;
    private final Map<Integer, PlacedRules.ForTable> placed;
    private final KbTables kb;
    private final MarkupConfig config;

    public MarkupPacketSource(TargetFacts target, Map<Integer, PlacedRules.ForTable> placed, KbTables kb, MarkupConfig config) {
        this.target = target;
        this.placed = placed;
        this.kb = kb;
        this.config = config;
    }

    /** The target tables that have placed rules but no row to judge (a typed header only), or that do not exist. */
    public List<Integer> skippedTables() {
        List<Integer> skipped = new ArrayList<>();
        for (int t : placed.keySet()) if (t < 1 || t > target.tableCount() || target.rows(t).size() < firstJudgedRow(t)) skipped.add(t);
        return skipped;
    }

    /** Row 1 is a header only when the document marks it so; otherwise it is a form row (a label and its input). */
    private int firstJudgedRow(int t) {
        return "header".equals(target.rowTypes(t).get(1)) ? 2 : 1;
    }

    @Override
    public List<Chunk> chunks(String targetCode, RunView run) throws IOException {
        List<Chunk> chunks = new ArrayList<>();
        try {
            for (Map.Entry<Integer, PlacedRules.ForTable> entry : placed.entrySet()) {
                int t = entry.getKey();
                int first = firstJudgedRow(t);
                if (t < 1 || t > target.tableCount() || target.rows(t).size() < first) continue;
                List<ObjectNode> kbTables = kbTables(entry.getValue());
                int rows = target.rows(t).size();
                for (int from = first, window = 1; from <= rows; from += config.judgeRows(), window++) {
                    int to = Math.min(rows, from + config.judgeRows() - 1);
                    String id = String.format("%s-T%02d-W%d", targetCode, t, window);
                    chunks.add(new Chunk(id + "_mk", packet(targetCode, id, t, from, to, entry.getValue(), kbTables)));
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Cannot build markup packets for " + targetCode + ": " + e.getMessage(), e);
        }
        return chunks;
    }

    private List<ObjectNode> kbTables(PlacedRules.ForTable table) throws Exception {
        List<Map.Entry<Integer, Integer>> ranked = new ArrayList<>(table.kbTables().entrySet());
        ranked.sort(Map.Entry.<Integer, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<ObjectNode> out = new ArrayList<>();
        for (int i = 0; i < Math.min(config.maxKbTables(), ranked.size()); i++) out.add(kb.table(ranked.get(i).getKey()));
        out.sort((a, b) -> Integer.compare(a.path("kbT").asInt(), b.path("kbT").asInt()));
        return out;
    }

    private ObjectNode packet(String code, String windowId, int t, int from, int to, PlacedRules.ForTable table, List<ObjectNode> kbTables) {
        List<List<String>> rows = target.rows(t);
        ObjectNode packet = NODES.objectNode();
        ObjectNode document = packet.putObject("document");
        document.put("code", code);
        document.put("T", t);
        document.put("windowId", windowId);
        document.put("judgeFromR", from);
        document.put("judgeToR", to);
        document.put("rowsInTable", rows.size());

        ObjectNode targetTable = packet.putObject("target");
        targetTable.put("T", t);
        ArrayNode targetRows = targetTable.putArray("rows");
        ArrayNode rowMarkup = targetTable.putArray("rowMarkup");
        for (int r = 1; r <= to; r++) {
            ObjectNode row = targetRows.addObject();
            row.put("R", r);
            ArrayNode cells = row.putArray("cells");
            boolean context = r > 1 && r < from;
            for (String cell : rows.get(r - 1)) cells.add(context ? cap(cell, CONTEXT_CELL_CAP) : cell);
            String type = target.rowTypes(t).get(r);
            if (type != null) rowMarkup.addObject().put("R", r).put("type", type);
        }
        packet.putObject("tableMarkup").put("kind", target.kind(t));

        ArrayNode rules = packet.putArray("placedRules");
        for (ObjectNode rule : table.rules()) {
            ArrayNode kept = NODES.arrayNode();
            for (JsonNode parameter : rule.path("parameters")) {
                if (parameter.path("R").isInt() && (parameter.path("R").asInt() < from || parameter.path("R").asInt() > to)) continue;
                ObjectNode copy = parameter.deepCopy();
                String kind = kbKind(kbTables, parameter.path("kb"));
                if (kind != null) {
                    if (kind.isEmpty()) copy.putNull("kbKind"); else copy.put("kbKind", kind);
                }
                kept.add(copy);
            }
            if (kept.isEmpty()) continue;
            ObjectNode copy = rules.addObject();
            copy.set("ruleName", rule.path("ruleName"));
            copy.set("parameters", kept);
        }
        ArrayNode kbOut = packet.putArray("kbTables");
        kbTables.forEach(kbOut::add);
        ArrayNode comments = packet.putArray("targetDocumentComments");
        for (JsonNode comment : target.comments()) if (comment.path("at").path("T").asInt(-1) == t) comments.add(comment);
        return packet;
    }

    /** The kind of the control the KB cell carries in the tables shown, "" when its row is shown but the cell has none, else null. */
    private static String kbKind(List<ObjectNode> kbTables, JsonNode kb) {
        if (!kb.isObject() || !kb.path("R").isInt() || !kb.path("C").isInt()) return null;
        for (JsonNode table : kbTables) {
            if (table.path("kbT").asInt() != kb.path("T").asInt()) continue;
            for (JsonNode row : table.path("rows")) {
                if (row.path("R").asInt() != kb.path("R").asInt()) continue;
                for (JsonNode cell : row.path("cells")) {
                    if (cell.path("C").asInt() == kb.path("C").asInt()) return cell.path("control").path("kind").asText("");
                }
                return "";
            }
        }
        return null;
    }

    private static String cap(String text, int n) {
        return text.length() <= n ? text : text.substring(0, n) + "…";
    }
}
