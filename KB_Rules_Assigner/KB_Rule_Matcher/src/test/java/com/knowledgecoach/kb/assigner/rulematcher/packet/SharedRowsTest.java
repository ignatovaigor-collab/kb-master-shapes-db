package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class SharedRowsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void aKbRowShownForSeveralParametersIsWrittenOnceAndTheOthersPointAtIt() throws Exception {
        ObjectNode item = (ObjectNode) MAPPER.readTree("""
                {"itemId": "X-1-001", "locationParameters": [
                  {"key": "g0.p0.r0", "kbHtmlRow": {"thisCellColumn": 2, "cells": [{"column": 1, "text": "Q"}], "rowInTable": 5}},
                  {"key": "g0.p1.r0", "kbHtmlRow": {"thisCellColumn": 2, "cells": [{"column": 1, "text": "Q"}], "rowInTable": 5}},
                  {"key": "g1.p0.r0", "kbHtmlRow": {"thisCellColumn": 3, "cells": [{"column": 1, "text": "Q"}], "rowInTable": 5}},
                  {"key": "g1.p1.r0", "kbHtmlRow": {"thisCellColumn": 2, "cells": [{"column": 1, "text": "Q"}], "rowInTable": 5}},
                  {"key": "g2.p0.r0", "kbAt": null}]}""");

        JsonNode locations = PacketBuilder.shareRepeatedRows(item).path("locationParameters");

        assertEquals(5, locations.get(0).path("kbHtmlRow").path("rowInTable").asInt());
        assertEquals("g0.p0.r0", locations.get(1).path("kbHtmlRow").path("sameAs").asText());
        assertEquals(1, locations.get(1).path("kbHtmlRow").size());
        assertEquals(3, locations.get(2).path("kbHtmlRow").path("thisCellColumn").asInt(), "another column is another row view");
        assertEquals("g0.p0.r0", locations.get(3).path("kbHtmlRow").path("sameAs").asText());
        assertEquals(true, locations.get(4).path("kbHtmlRow").isMissingNode());
    }
}
