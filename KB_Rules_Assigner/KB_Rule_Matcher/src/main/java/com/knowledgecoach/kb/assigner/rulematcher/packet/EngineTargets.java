package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: where the deterministic engine put each item's parameters in the target, as table, row and cell numbers.
 * Place: the engine side of the Studio's engineProposal; the packets never carry it, only the review compares with it.
 * Contract: item ids and parameter keys are those of the packets; a parameter the engine left unmapped is not listed.
 * Verification: EngineTargetsTest.
 */
public final class EngineTargets {

    private EngineTargets() {}

    /** Item id (CODE-NNN) to its engine placements: {key, role, T, R, C}, with R and C null for a table or row. */
    public static Map<String, ArrayNode> read(Connection run, String runId, Path enrichedTarget, ObjectMapper mapper) throws Exception {
        RunView view = new PlacementReader(mapper).read(run, runId);
        TargetView target = TargetView.load(enrichedTarget, mapper);
        Map<String, ArrayNode> out = new LinkedHashMap<>();
        int index = 0;
        for (JsonNode placement : view.json().path("placements")) {
            index++;
            ArrayNode list = mapper.createArrayNode();
            for (JsonNode p : placement.path("parameters")) {
                int[] at = target.positions.get(p.path("targetObjectId").asText(""));
                if (at == null) continue;
                ObjectNode o = list.addObject();
                o.put("key", "g" + p.path("groupPosition").asInt() + ".p" + p.path("parameterPosition").asInt()
                        + ".r" + p.path("repetitionIndex").asInt());
                o.put("role", p.path("role").asText());
                o.put("T", at[0]);
                if (at.length > 1) o.put("R", at[1]); else o.putNull("R");
                if (at.length > 2) o.put("C", at[2]); else o.putNull("C");
            }
            out.put(view.targetCode() + "-" + String.format("%03d", index), list);
        }
        return out;
    }
}
