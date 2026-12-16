package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Purpose: decides which markup entries (controls, child rows) of a markup job are applied and which go to review.
 * Place: used by Consolidator; the markup job is the pass 4 job that extends the placement job of the run.
 * Contract: applied only if usable and at the policy confidence; a child row also needs a consistent applied parent.
 * Verification: ConsolidatorTest.
 */
final class MarkupMerger {

    static final String HIERARCHY_CONFIDENCE = "HIGH";

    private final ObjectMapper mapper;

    MarkupMerger(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    private static int rank(String confidence) {
        return switch (confidence == null ? "" : confidence) {
            case "HIGH" -> 3;
            case "MEDIUM" -> 2;
            case "LOW" -> 1;
            default -> 0;
        };
    }

    /** The `markup` section of the consolidated result: every entry with applied and, when it is not, a reason. */
    ObjectNode merge(String jobId, List<ObjectNode> decisions, String controlsConfidence) {
        ObjectNode out = mapper.createObjectNode();
        out.put("jobId", jobId);
        ObjectNode policy = out.putObject("policy");
        policy.put("controlsConfidence", controlsConfidence);
        policy.put("hierarchyConfidence", HIERARCHY_CONFIDENCE);

        List<ObjectNode> controlDecisions = new ArrayList<>();
        List<ObjectNode> hierarchyDecisions = new ArrayList<>();
        for (ObjectNode d : decisions) {
            if ("CONTROL".equals(d.path("verdict").asText())) controlDecisions.add(d);
            else if ("HIERARCHY".equals(d.path("verdict").asText())) hierarchyDecisions.add(d);
        }
        controlDecisions.sort(Comparator.<ObjectNode>comparingInt(d -> d.path("T").asInt()).thenComparingInt(d -> d.path("R").asInt())
                .thenComparingInt(d -> d.path("C").asInt()));
        hierarchyDecisions.sort(Comparator.<ObjectNode>comparingInt(d -> d.path("T").asInt()).thenComparingInt(d -> d.path("R").asInt()));

        ArrayNode controls = out.putArray("controls");
        java.util.Set<String> seenCells = new java.util.HashSet<>();
        for (ObjectNode d : controlDecisions) {
            ObjectNode entry = common(d);
            entry.put("C", d.path("C").asInt());
            entry.set("kind", d.path("kind"));
            entry.set("cloneFrom", d.path("cloneFrom"));
            boolean first = seenCells.add(d.path("T").asInt() + ":" + d.path("R").asInt() + ":" + d.path("C").asInt());
            String reason = !first ? "DUPLICATE" : !d.path("usable").asBoolean() ? "FLAGGED"
                    : rank(d.path("confidence").asText()) < rank(controlsConfidence) ? "BELOW_POLICY" : null;
            decide(entry, reason);
            controls.add(entry);
        }

        ArrayNode hierarchy = out.putArray("hierarchy");
        Map<String, ObjectNode> byRow = new HashMap<>();
        for (ObjectNode d : hierarchyDecisions) {
            ObjectNode entry = common(d);
            entry.put("parentR", d.path("parentR").asInt());
            entry.put("level", d.path("level").asInt());
            String key = d.path("T").asInt() + ":" + d.path("R").asInt();
            String reason = null;
            if (byRow.containsKey(key)) reason = "DUPLICATE";
            else if (!d.path("usable").asBoolean()) reason = "FLAGGED";
            else if (rank(d.path("confidence").asText()) < rank(HIERARCHY_CONFIDENCE)) reason = "BELOW_POLICY";
            else {
                ObjectNode parent = byRow.get(d.path("T").asInt() + ":" + d.path("parentR").asInt());
                if (parent == null) {
                    if (d.path("level").asInt() != 1) reason = "LEVEL_INCONSISTENT";
                } else if (!parent.path("applied").asBoolean()) {
                    reason = "PARENT_NOT_APPLIED";
                } else if (d.path("level").asInt() != parent.path("level").asInt() + 1) {
                    reason = "LEVEL_INCONSISTENT";
                }
            }
            decide(entry, reason);
            byRow.putIfAbsent(key, entry);
            hierarchy.add(entry);
        }
        return out;
    }

    private ObjectNode common(ObjectNode d) {
        ObjectNode entry = mapper.createObjectNode();
        entry.put("itemId", d.path("itemId").asText());
        entry.put("T", d.path("T").asInt());
        entry.put("R", d.path("R").asInt());
        entry.set("confidence", d.path("confidence"));
        entry.set("evidence", d.path("evidence").isArray() ? d.path("evidence") : mapper.createArrayNode());
        entry.set("flags", d.path("flags").isArray() ? d.path("flags") : mapper.createArrayNode());
        return entry;
    }

    /** A null reason means applied. */
    private void decide(ObjectNode entry, String reason) {
        entry.put("applied", reason == null);
        if (reason == null) entry.putNull("reason"); else entry.put("reason", reason);
    }

    /** Counts for the summary: applied and for-review entries of both kinds, and the reasons entries were not applied. */
    void summarize(ObjectNode markup, ObjectNode summary) {
        int controlsApplied = 0, controlsForReview = 0, rowsApplied = 0, rowsForReview = 0;
        Map<String, Integer> reasons = new TreeMap<>();
        for (JsonNode c : markup.path("controls")) {
            if (c.path("applied").asBoolean()) controlsApplied++;
            else {
                controlsForReview++;
                reasons.merge(c.path("reason").asText(), 1, Integer::sum);
            }
        }
        for (JsonNode h : markup.path("hierarchy")) {
            if (h.path("applied").asBoolean()) rowsApplied++;
            else {
                rowsForReview++;
                reasons.merge(h.path("reason").asText(), 1, Integer::sum);
            }
        }
        summary.put("markupControlsApplied", controlsApplied);
        summary.put("markupControlsForReview", controlsForReview);
        summary.put("markupRowsApplied", rowsApplied);
        summary.put("markupRowsForReview", rowsForReview);
        ObjectNode byReason = summary.putObject("markupNotApplied");
        reasons.forEach(byReason::put);
    }
}
