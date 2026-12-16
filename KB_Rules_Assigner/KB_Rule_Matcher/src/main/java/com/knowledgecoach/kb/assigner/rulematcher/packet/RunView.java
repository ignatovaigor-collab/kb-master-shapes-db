package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: the placements of one matcher run as the packet builder reads them, with the run's identity.
 * Place: built by {@link PlacementReader} from the run database; json has the Studio's run shape (placements[]).
 * Contract: item ids are CODE-NNN with NNN the 1-based position of the placement, so the proposal order must be kept.
 */
public record RunView(String runId, String targetCode, String buildId, Long parentDocumentId, String sourceMode,
        JsonNode json) {

    /** Item id to the KB rule instance id it came from; placements without a source instance are left out. */
    public Map<String, String> itemSources() {
        Map<String, String> out = new LinkedHashMap<>();
        int index = 0;
        for (JsonNode placement : json.path("placements")) {
            index++;
            String source = placement.path("sourceRuleInstanceId").asText("");
            if (!source.isEmpty()) out.put(targetCode + "-" + String.format("%03d", index), source);
        }
        return out;
    }
}
