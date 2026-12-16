package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Purpose: supplies the LLM packets, already chunked, for one target document.
 * Place: from the Studio's PacketSource; {@link PacketBuilder} is the implementation, tests supply stored packets.
 */
public interface PacketSource {

    /** One request to the model: a name and the packet JSON it carries. */
    record Chunk(String name, JsonNode packet) {
        /** The ids of the units to decide: items, candidates, or the one table window of a markup packet. */
        public List<String> itemIds() {
            List<String> ids = new ArrayList<>();
            for (JsonNode item : packet.path("items")) ids.add(item.path("itemId").asText());
            for (JsonNode candidate : packet.path("candidates")) ids.add(candidate.path("candId").asText());
            String window = packet.path("document").path("windowId").asText("");
            if (!window.isEmpty()) ids.add(window);
            return ids;
        }
    }

    /** The chunks for a target; run is the placement view of one matcher run. */
    List<Chunk> chunks(String targetCode, RunView run) throws IOException;
}
