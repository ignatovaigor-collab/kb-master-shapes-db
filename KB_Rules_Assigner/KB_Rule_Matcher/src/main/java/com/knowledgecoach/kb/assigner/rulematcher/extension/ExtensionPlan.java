package com.knowledgecoach.kb.assigner.rulematcher.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;

/**
 * Purpose: the extension candidates of one document with the context the model needs to judge them.
 * Place: produced by {@link ExtensionCandidates}; {@link ExtensionPacketSource} turns it into packets.
 * Contract: grids hold the visible target tables by table number; a candidate is one rule on one row of one table.
 * The screening counts say why rule groups failed or qualified, even when there are no candidates.
 */
public record ExtensionPlan(String code, JsonNode overview, JsonNode comments, Map<String, JsonNode> ruleDefinitions,
        Map<Integer, JsonNode> grids, List<ObjectNode> candidates, ObjectNode screening) {

    public boolean isEmpty() {
        return candidates.isEmpty();
    }
}
