package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: a KB table as the markup pass shows it: row texts, row levels and parents, and the control of each cell.
 * Place: the KB half of the markup packets; opened per parent document on a read-only KB connection.
 * Contract: R and C are the 1-based visible numbers of the KB; a top-level row has level 0 and no parentR.
 * Verification: KbTableMarkupTest.
 */
public final class KbTableMarkup {
    static final int TEXT_CAP = 160;

    private final KbSource source;
    private final ObjectMapper mapper;

    public KbTableMarkup(Connection kb, String buildId, long documentId, ObjectMapper mapper) {
        this.source = new KbSource(kb, buildId, documentId, mapper);
        this.mapper = mapper;
    }

    /** {kbT, rows:[{R, level, parentR?, cells:[{C, text?, control?}]}]}; a cell with neither text nor control is left out. */
    public ObjectNode table(int kbT) throws Exception {
        List<List<String>> rows = source.tables(Set.of(kbT)).getOrDefault(kbT, List.of());
        Map<Integer, int[]> children = source.rowHierarchy(kbT);
        ObjectNode table = mapper.createObjectNode();
        table.put("kbT", kbT);
        ArrayNode out = table.putArray("rows");
        for (int r = 1; r <= rows.size(); r++) {
            ObjectNode row = out.addObject();
            row.put("R", r);
            int[] child = children.get(r);
            row.put("level", child == null ? 0 : child[0]);
            if (child != null) row.put("parentR", child[1]);
            ArrayNode cells = row.putArray("cells");
            List<String> texts = rows.get(r - 1);
            for (int c = 1; c <= texts.size(); c++) {
                String text = PacketBuilder.norm(texts.get(c - 1));
                ObjectNode control = source.markupControlForCell(kbT, r, c);
                if (text.isEmpty() && control == null) continue;
                ObjectNode cell = cells.addObject();
                cell.put("C", c);
                if (!text.isEmpty()) cell.put("text", PacketBuilder.cap(text, TEXT_CAP));
                if (control != null) cell.set("control", control);
            }
        }
        return table;
    }
}
