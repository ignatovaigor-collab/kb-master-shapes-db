package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: what the suggestion pass reads of the finished passes: which rules were placed on which table of the target.
 * Place: loaded from the run database, like the extension input; it holds no engine result and no answer key.
 * Contract: placed counts assigned, usable decisions per rule id and table; other tables stay open for the rule.
 * Verification: SuggestionInputTest.
 */
public record SuggestionInput(String code, Map<Integer, Map<String, Integer>> placed, Map<String, String> names) {

    /** The extension job may be null when pass 2 made none. */
    public static SuggestionInput load(JudgementStore store, String placementJobId, String extensionJobId, String code) throws Exception {
        Map<Integer, Map<String, Integer>> placed = new TreeMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (JsonNode d : store.decisions(placementJobId, code)) {
            if (!assigned(d)) continue;
            Set<Integer> tables = new LinkedHashSet<>();
            for (JsonNode p : d.path("placements")) if (p.path("T").isInt()) tables.add(p.path("T").asInt());
            for (int t : tables) count(placed, names, t, d);
        }
        if (extensionJobId != null) {
            for (JsonNode d : store.decisions(extensionJobId, code)) {
                if (assigned(d) && d.path("T").isInt()) count(placed, names, d.path("T").asInt(), d);
            }
        }
        return new SuggestionInput(code, placed, names);
    }

    private static boolean assigned(JsonNode decision) {
        return "ASSIGN".equals(decision.path("verdict").asText()) && decision.path("usable").asBoolean();
    }

    private static void count(Map<Integer, Map<String, Integer>> placed, Map<String, String> names, int table, JsonNode decision) {
        String id = decision.path("ruleId").asText("");
        if (id.isEmpty()) return;
        names.putIfAbsent(id, decision.path("ruleName").asText(id));
        placed.computeIfAbsent(table, k -> new LinkedHashMap<>()).merge(id, 1, Integer::sum);
    }

    /** The rules placed on table t, by rule id, with how many placements each has; empty when none. */
    public Map<String, Integer> placedOn(int t) {
        return placed.getOrDefault(t, Map.of());
    }

    /** The rule's name as the judged decisions gave it; the id when unknown. */
    public String nameOf(String ruleId) {
        return names.getOrDefault(ruleId, ruleId);
    }
}
