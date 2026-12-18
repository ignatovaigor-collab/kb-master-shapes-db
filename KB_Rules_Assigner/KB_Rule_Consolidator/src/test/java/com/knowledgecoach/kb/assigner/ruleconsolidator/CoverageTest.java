package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

class CoverageTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    @Test
    void anInputCellNoAppliedRuleTouchesIsListedAndTheCoveredOnesAreNot() throws Exception {
        ArrayNode items = (ArrayNode) json("[{\"applied\":true,\"placements\":[{\"T\":1,\"R\":2,\"C\":2},{\"T\":1,\"R\":3,\"C\":null},{\"T\":1,\"R\":null,\"C\":4}]},"
                + "{\"applied\":false,\"placements\":[{\"T\":1,\"R\":5,\"C\":2}]},"
                + "{\"applied\":true,\"placements\":[{\"T\":2,\"R\":null,\"C\":null}]}]");
        JsonNode markup = json("{\"controls\":["
                + "{\"T\":1,\"R\":2,\"C\":2,\"kind\":\"SELECT\",\"applied\":true,\"flags\":[]},"      // the cell itself
                + "{\"T\":1,\"R\":3,\"C\":2,\"kind\":\"TEXT\",\"applied\":true,\"flags\":[]},"        // its row
                + "{\"T\":1,\"R\":6,\"C\":4,\"kind\":\"TEXT\",\"applied\":true,\"flags\":[]},"        // its column
                + "{\"T\":2,\"R\":9,\"C\":9,\"kind\":\"TEXT\",\"applied\":true,\"flags\":[]},"        // its table
                + "{\"T\":1,\"R\":5,\"C\":2,\"kind\":\"SELECT\",\"confidence\":\"MEDIUM\",\"applied\":false,\"flags\":[]},"
                + "{\"T\":1,\"R\":4,\"C\":2,\"kind\":\"TEXT\",\"applied\":false,\"flags\":[\"CELL_HAS_TEXT\"]},"
                + "{\"T\":1,\"R\":1,\"C\":2,\"kind\":\"TEXT\",\"confidence\":\"HIGH\",\"applied\":true,\"flags\":[]},"
                + "{\"T\":3,\"R\":1,\"C\":1,\"kind\":\"TEXT\",\"applied\":true,\"flags\":[]}]}");   // a table no applied rule touches

        ArrayNode out = Coverage.inputCellsWithoutRule(MAPPER, items, markup);

        assertEquals(2, out.size());
        assertEquals(1, out.get(0).path("R").asInt());
        assertEquals(true, out.get(0).path("controlApplied").asBoolean());
        assertEquals(5, out.get(1).path("R").asInt());
        assertEquals(false, out.get(1).path("controlApplied").asBoolean());
    }
}
