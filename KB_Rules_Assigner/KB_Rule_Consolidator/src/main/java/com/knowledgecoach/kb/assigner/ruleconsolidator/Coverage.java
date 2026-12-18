package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: lists markup input cells that no applied rule touches, so a gap such as a missing diagnostic shows.
 * Place: stage 3, after the markup merge; advisory, it never changes what is applied.
 * Contract: covered by an applied placement on the cell, row, column or table; only touched tables are listed.
 * Verification: CoverageTest.
 */
final class Coverage {

    private Coverage() {}

    static ArrayNode inputCellsWithoutRule(ObjectMapper mapper, ArrayNode items, JsonNode markup) {
        Set<String> covered = new HashSet<>();
        Set<Integer> touchedTables = new HashSet<>();
        for (JsonNode item : items) {
            if (!item.path("applied").asBoolean()) continue;
            for (JsonNode p : item.path("placements")) {
                String row = p.path("R").isInt() ? String.valueOf(p.path("R").asInt()) : "*";
                String cell = p.path("C").isInt() ? String.valueOf(p.path("C").asInt()) : "*";
                covered.add(p.path("T").asInt() + "." + row + "." + cell);
                touchedTables.add(p.path("T").asInt());
            }
        }
        TreeMap<String, ObjectNode> out = new TreeMap<>();
        for (JsonNode c : markup.path("controls")) {
            if (c.path("flags").size() > 0) continue;
            int t = c.path("T").asInt(), r = c.path("R").asInt(), col = c.path("C").asInt();
            if (!touchedTables.contains(t)) continue;
            if (covered.contains(t + "." + r + "." + col) || covered.contains(t + "." + r + ".*") || covered.contains(t + ".*." + col)
                    || covered.contains(t + ".*.*")) continue;
            ObjectNode o = mapper.createObjectNode();
            o.put("T", t);
            o.put("R", r);
            o.put("C", col);
            o.set("kind", c.path("kind"));
            o.set("confidence", c.path("confidence"));
            o.put("controlApplied", c.path("applied").asBoolean());
            out.putIfAbsent(String.format("%04d.%05d.%03d", t, r, col), o);
        }
        ArrayNode list = mapper.createArrayNode();
        out.values().forEach(list::add);
        return list;
    }
}
