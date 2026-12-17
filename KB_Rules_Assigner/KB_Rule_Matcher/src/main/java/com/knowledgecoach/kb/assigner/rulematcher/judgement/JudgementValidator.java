package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: checks a model response against the packet it answered: each item once, only its own keys, only real cells.
 * Place: copied from the Studio's JudgementValidator; blocking problems fail the chunk, other problems become flags.
 * Contract: a location is a cell, a row (C null), a whole column (R null, C set) or a whole table (both null).
 * Verification: JudgementValidatorTest.
 */
public final class JudgementValidator implements ResponseValidator {
    public record Checked(JsonNode decision, List<String> flags, boolean usable) {}

    public record Outcome(List<String> errors, List<Checked> decisions, List<JsonNode> additional) {
        public boolean ok() { return errors.isEmpty(); }
    }

    private final ObjectMapper mapper;

    public JudgementValidator(ObjectMapper mapper) { this.mapper = mapper; }

    @Override
    public Outcome validate(JsonNode packet, String responseContent) {
        List<String> errors = new ArrayList<>();
        JsonNode response;
        try {
            response = mapper.readTree(responseContent);
        } catch (Exception e) {
            return new Outcome(List.of("Response is not valid JSON"), List.of(), List.of());
        }

        Map<String, JsonNode> items = new HashMap<>();
        for (JsonNode item : packet.path("items")) items.put(item.path("itemId").asText(), item);
        Map<Integer, JsonNode> grids = new HashMap<>();
        for (JsonNode table : packet.path("targetTables")) grids.put(table.path("T").asInt(), table.path("rows"));
        for (JsonNode table : packet.path("allTargetTables")) grids.putIfAbsent(table.path("T").asInt(), table.path("rows"));
        JsonNode single = packet.path("targetTableForThisChunk");
        if (single.isObject()) grids.putIfAbsent(single.path("T").asInt(), single.path("rows"));
        for (JsonNode overview : packet.path("document").path("targetTablesOverview")) grids.putIfAbsent(overview.path("T").asInt(), null);

        Set<String> seen = new HashSet<>();
        List<Checked> checked = new ArrayList<>();
        for (JsonNode decision : response.path("decisions")) {
            String id = decision.path("itemId").asText();
            JsonNode item = items.get(id);
            if (item == null) {
                errors.add("Unknown item " + id);
                continue;
            }
            if (!seen.add(id)) {
                errors.add("Item decided more than once: " + id);
                continue;
            }
            checked.add(check(item, decision, grids));
        }
        Set<String> missing = new LinkedHashSet<>(items.keySet());
        missing.removeAll(seen);
        if (!missing.isEmpty()) errors.add("Items without a decision: " + String.join(", ", missing));

        List<JsonNode> additional = new ArrayList<>();
        for (JsonNode extra : response.path("additionalPlacements")) additional.add(extra);
        return new Outcome(errors, checked, additional);
    }

    private Checked check(JsonNode item, JsonNode decision, Map<Integer, JsonNode> grids) {
        List<String> flags = new ArrayList<>();
        boolean usable = true;
        Set<String> keys = new LinkedHashSet<>();
        Set<String> outsideDocument = new HashSet<>();
        for (JsonNode p : item.path("locationParameters")) {
            keys.add(p.path("key").asText());
            if (p.path("kbSourceOutsideDocument").asBoolean(false)) outsideDocument.add(p.path("key").asText());
        }
        String verdict = decision.path("verdict").asText();
        Set<String> placed = new HashSet<>();
        for (JsonNode p : decision.path("placements")) {
            String key = p.path("key").asText();
            placed.add(key);
            if (!keys.contains(key)) {
                flags.add("UNKNOWN_KEY " + key);
                usable = false;
                continue;
            }
            if (!cellExists(grids, p)) {
                flags.add("INVALID_CELL " + key);
                usable = false;
            }
        }
        if ("ASSIGN".equals(verdict)) {
            if (placed.isEmpty()) {
                flags.add("ASSIGN_WITHOUT_PLACEMENT");
                usable = false;
            }
            Set<String> absent = new LinkedHashSet<>(keys);
            absent.removeAll(placed);
            absent.removeAll(outsideDocument);
            if (!absent.isEmpty()) flags.add("PARTIAL_PLACEMENT " + String.join(",", absent));
            for (String key : outsideDocument) if (!placed.contains(key)) flags.add("SOURCE_OUTSIDE_DOCUMENT " + key);
        } else if (!placed.isEmpty()) {
            flags.add(verdict + "_WITH_PLACEMENT");
            usable = false;
        }
        ObjectNode copy = decision.deepCopy();
        copy.put("ruleId", item.path("ruleId").asText());
        copy.put("ruleName", item.path("ruleName").asText());
        return new Checked(copy, flags, usable);
    }

    private static boolean cellExists(Map<Integer, JsonNode> grids, JsonNode p) {
        int table = p.path("T").asInt();
        if (!grids.containsKey(table)) return false;
        JsonNode rows = grids.get(table);
        boolean hasRow = !p.path("R").isNull() && !p.path("R").isMissingNode();
        boolean hasCell = !p.path("C").isNull() && !p.path("C").isMissingNode();
        if (!hasRow) return !hasCell || columnExists(rows, p.path("C").asInt());
        if (rows == null) return true;
        int row = p.path("R").asInt();
        if (row < 1 || row > rows.size()) return false;
        if (!hasCell) return true;
        int cell = p.path("C").asInt();
        return cell >= 1 && cell <= rows.get(row - 1).size();
    }

    /** A whole column (R null, C set) exists when some row of the table has that many cells; an unknown grid is accepted. */
    private static boolean columnExists(JsonNode rows, int column) {
        if (rows == null) return column >= 1;
        int widest = 0;
        for (JsonNode row : rows) widest = Math.max(widest, row.size());
        return column >= 1 && column <= widest;
    }
}
