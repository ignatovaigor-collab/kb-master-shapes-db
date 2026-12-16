package com.knowledgecoach.kb.assigner.rulematcher.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: finds the rows of a new document that a rule pass 1 placed on some rows might also belong on.
 * Place: port of the experiment's ext_candidates.py minus the answer-key labels; reads pass-1 packets and decisions.
 * Contract: a rule qualifies when the KB table carries it on at least minKbRows rows, density of the body rows or more.
 * Verification: ExtensionCandidatesTest.
 */
public final class ExtensionCandidates {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private ExtensionCandidates() {}

    private record Cell(String role, Integer column) {}

    private record Assignment(String itemId, int row, List<Cell> cells) {
        String patternKey() {
            return cells.stream().map(c -> c.role() + "|" + c.column()).sorted().reduce("", (a, b) -> a + ";" + b);
        }
    }

    public static ExtensionPlan generate(ExtensionInput input, ExtensionConfig config) {
        Map<String, JsonNode> items = new LinkedHashMap<>();
        Map<Integer, JsonNode> grids = new TreeMap<>();
        Map<Integer, JsonNode> kbRows = new TreeMap<>();
        Map<String, JsonNode> ruleDefinitions = new LinkedHashMap<>();
        JsonNode comments = null;
        JsonNode overview = NODES.arrayNode();
        for (JsonNode packet : input.packets()) {
            for (JsonNode item : packet.path("items")) items.put(item.path("itemId").asText(), item);
            for (JsonNode kt : packet.path("kbSourceTables")) kbRows.put(kt.path("kbT").asInt(), kt.path("rows"));
            for (JsonNode table : packet.path("targetTables")) grids.putIfAbsent(table.path("T").asInt(), table.path("rows"));
            if (comments == null) comments = packet.path("targetDocumentComments");
            packet.path("ruleDefinitions").fields().forEachRemaining(e -> ruleDefinitions.put(e.getKey(), e.getValue()));
            overview = packet.path("document").path("targetTablesOverview");
        }

        // the rows of each KB table that carry a rule, from every item of the document
        Map<String, Set<Integer>> kbRuleRows = new HashMap<>();
        for (JsonNode item : items.values()) {
            for (JsonNode location : item.path("locationParameters")) {
                JsonNode at = location.path("kbAt");
                if (at.isObject() && at.path("R").isInt() && at.path("R").asInt() != 0) {
                    kbRuleRows.computeIfAbsent(item.path("ruleId").asText() + "\u0000" + at.path("T").asInt(), k -> new HashSet<>())
                            .add(at.path("R").asInt());
                }
            }
        }

        // the cell-level, single-row ASSIGN decisions of pass 1, by rule and target table
        Map<String, List<Assignment>> assigned = new LinkedHashMap<>();
        Map<String, Integer> tableOf = new HashMap<>();
        int acceptedPlacements = 0;
        for (ObjectNode decision : input.decisions()) {
            if (!"ASSIGN".equals(decision.path("verdict").asText()) || !decision.path("usable").asBoolean(false)) continue;
            JsonNode item = items.get(decision.path("itemId").asText());
            if (item == null) continue;
            acceptedPlacements++;
            Map<String, String> roles = new HashMap<>();
            for (JsonNode l : item.path("locationParameters")) roles.put(l.path("key").asText(), l.path("role").asText());
            Set<Integer> tables = new LinkedHashSet<>();
            Set<Integer> rows = new LinkedHashSet<>();
            boolean rowLevel = false;
            boolean missingRow = false;
            Set<Cell> cells = new LinkedHashSet<>();
            for (JsonNode p : decision.path("placements")) {
                tables.add(p.path("T").asInt());
                if (p.path("R").isNull() || p.path("R").isMissingNode()) missingRow = true; else rows.add(p.path("R").asInt());
                Integer column = p.path("C").isNull() || p.path("C").isMissingNode() ? null : p.path("C").asInt();
                if (column == null) rowLevel = true;
                cells.add(new Cell(roles.getOrDefault(p.path("key").asText(), "?"), column));
            }
            if (tables.size() != 1 || rows.size() != 1 || missingRow || rowLevel) continue;
            int table = tables.iterator().next();
            String key = item.path("ruleId").asText() + "\u0000" + table;
            tableOf.put(key, table);
            assigned.computeIfAbsent(key, k -> new ArrayList<>()).add(new Assignment(decision.path("itemId").asText(),
                    rows.iterator().next(), new ArrayList<>(cells)));
        }

        List<ObjectNode> candidates = new ArrayList<>();
        int noKbTable = 0;
        int tooFewKbRows = 0;
        int tooSparse = 0;
        int noTargetTable = 0;
        int qualified = 0;
        int rowsAlreadyPlacedOrBlank = 0;
        for (Map.Entry<String, List<Assignment>> entry : assigned.entrySet()) {
            String ruleId = entry.getKey().substring(0, entry.getKey().indexOf('\u0000'));
            int table = tableOf.get(entry.getKey());
            List<Assignment> list = entry.getValue();

            Map<Integer, Integer> kbTables = new LinkedHashMap<>();
            for (Assignment a : list) {
                for (JsonNode l : items.get(a.itemId()).path("locationParameters")) {
                    if (l.path("kbAt").isObject()) kbTables.merge(l.path("kbAt").path("T").asInt(), 1, Integer::sum);
                }
            }
            if (kbTables.isEmpty()) {
                noKbTable++;
                continue;
            }
            int kbTable = mostCommon(kbTables);
            int bodyRows = kbRows.containsKey(kbTable) ? kbRows.get(kbTable).size() : 0;
            int ruleRows = kbRuleRows.getOrDefault(ruleId + "\u0000" + kbTable, Set.of()).size();
            if (bodyRows < 2 || ruleRows < config.minKbRows()) {
                tooFewKbRows++;
                continue;
            }
            if ((double) ruleRows / (bodyRows - 1) < config.density()) {
                tooSparse++;
                continue;
            }

            Map<String, Integer> patterns = new LinkedHashMap<>();
            Map<String, List<Cell>> patternCells = new LinkedHashMap<>();
            for (Assignment a : list) {
                patterns.merge(a.patternKey(), 1, Integer::sum);
                patternCells.putIfAbsent(a.patternKey(), a.cells());
            }
            List<Cell> pattern = new ArrayList<>(patternCells.get(mostCommon(patterns)));
            pattern.sort(Comparator.comparing(ExtensionCandidates::pythonKey));
            Set<Integer> used = new HashSet<>();
            for (Assignment a : list) used.add(a.row());
            JsonNode grid = grids.get(table);
            if (grid == null) {
                noTargetTable++;
                continue;
            }
            qualified++;
            for (int r = 2; r <= grid.size(); r++) {
                if (used.contains(r) || blankRow(grid.get(r - 1))) {
                    rowsAlreadyPlacedOrBlank++;
                    continue;
                }
                ObjectNode candidate = NODES.objectNode();
                candidate.put("candId", String.format("%s-X%03d", input.code(), candidates.size() + 1));
                candidate.put("ruleId", ruleId);
                candidate.put("ruleName", items.get(list.get(0).itemId()).path("ruleName").asText());
                candidate.put("T", table);
                candidate.put("R", r);
                ArrayNode cellNodes = candidate.putArray("cells");
                for (Cell c : pattern) {
                    ObjectNode node = cellNodes.addObject();
                    node.put("role", c.role());
                    if (c.column() == null) node.putNull("C"); else node.put("C", c.column());
                }
                candidate.set("targetRowText", grid.get(r - 1));
                ArrayNode examples = candidate.putArray("examples");
                for (Assignment a : list.subList(0, Math.min(config.maxExamples(), list.size()))) {
                    ObjectNode example = examples.addObject();
                    example.put("itemId", a.itemId());
                    String label = kbRowLabel(items.get(a.itemId()));
                    if (label == null) example.putNull("kbRowLabel"); else example.put("kbRowLabel", label);
                    example.put("targetRow", a.row());
                }
                candidates.add(candidate);
            }
        }
        Set<Integer> candidateTables = new LinkedHashSet<>();
        Set<String> candidateRules = new LinkedHashSet<>();
        for (ObjectNode c : candidates) {
            candidateTables.add(c.path("T").asInt());
            candidateRules.add(c.path("ruleId").asText());
        }
        Map<Integer, JsonNode> usedGrids = new TreeMap<>();
        for (int t : candidateTables) usedGrids.put(t, grids.get(t));
        Map<String, JsonNode> usedRules = new LinkedHashMap<>();
        for (String id : candidateRules) usedRules.put(id, ruleDefinitions.get(id));
        ObjectNode screening = NODES.objectNode();
        screening.put("acceptedPlacements", acceptedPlacements);
        screening.put("singleRowPlacements", assigned.values().stream().mapToInt(List::size).sum());
        screening.put("ruleGroups", assigned.size());
        screening.put("noKbTable", noKbTable);
        screening.put("tooFewKbRows", tooFewKbRows);
        screening.put("tooSparse", tooSparse);
        screening.put("noTargetTable", noTargetTable);
        screening.put("qualifiedGroups", qualified);
        screening.put("rowsAlreadyPlacedOrBlank", rowsAlreadyPlacedOrBlank);
        screening.put("candidateRows", candidates.size());
        screening.put("minKbRows", config.minKbRows());
        screening.put("density", config.density());
        return new ExtensionPlan(input.code(), overview, comments == null ? NODES.arrayNode() : comments, usedRules, usedGrids, candidates, screening);
    }

    /** The first key with the highest count, like Counter.most_common(1). */
    private static <K> K mostCommon(Map<K, Integer> counts) {
        K best = null;
        int bestCount = -1;
        for (Map.Entry<K, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    /** The experiment ordered the cells by the text of the (role, column) pair; keep that order. */
    private static String pythonKey(Cell cell) {
        return "('" + cell.role() + "', " + (cell.column() == null ? "None" : cell.column()) + ")";
    }

    private static boolean blankRow(JsonNode row) {
        for (JsonNode cell : row) if (!cell.asText("").strip().isEmpty()) return false;
        return true;
    }

    /** The first non-blank cell of the KB row an example item was placed on; the packets of pass 1 carry no row label. */
    private static String kbRowLabel(JsonNode item) {
        for (JsonNode l : item.path("locationParameters")) {
            JsonNode cells = l.path("kbRowCells");
            if (!l.path("kbAt").isObject() || !cells.isArray()) continue;
            for (JsonNode cell : cells) {
                String text = cell.asText("").strip();
                if (!text.isEmpty()) return text.length() <= 120 ? text : text.substring(0, 120);
            }
        }
        return null;
    }
}
