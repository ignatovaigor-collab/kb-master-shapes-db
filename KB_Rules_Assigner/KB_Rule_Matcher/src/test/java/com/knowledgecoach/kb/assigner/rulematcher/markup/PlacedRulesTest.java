package com.knowledgecoach.kb.assigner.rulematcher.markup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlacedRulesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private static final String PACKETS = """
            [{"items": [
              {"itemId": "X-001", "locationParameters": [
                {"key": "g0.p0.r0", "role": "Target", "kbAt": {"T": 4, "R": 2, "C": 3}, "kbControl": {"type": "signoff"}},
                {"key": "g0.p1.r0", "role": "Source", "kbAt": {"T": 4, "R": 2, "C": null}, "kbControl": null}]},
              {"itemId": "X-003", "locationParameters": [
                {"key": "g0.p0.r0", "role": "Target", "kbAt": null, "kbControl": null, "kbExpectedControl": "singleSelect:abc"}]}
            ]}]""";

    private static List<JsonNode> packets() throws Exception {
        List<JsonNode> out = new ArrayList<>();
        json(PACKETS).forEach(out::add);
        return out;
    }

    @Test
    void anAppliedItemGivesOneRulePerTableWithTheKbCellAndKindOfEachParameter() throws Exception {
        JsonNode items = json("""
                [{"itemId": "X-001", "pass": "PLACEMENT", "applied": true, "ruleName": "Copy Data", "placements": [
                   {"key": "g0.p0.r0", "T": 1, "R": 2, "C": 3}, {"key": "g0.p1.r0", "T": 1, "R": 2}]},
                 {"itemId": "X-002", "pass": "PLACEMENT", "applied": false, "ruleName": "Other", "placements": [
                   {"key": "g0.p0.r0", "T": 1, "R": 9, "C": 1}]}]""");

        Map<Integer, PlacedRules.ForTable> byTable = PlacedRules.byTable(items, packets(), MAPPER);

        assertEquals(List.of(1), List.copyOf(byTable.keySet()));
        PlacedRules.ForTable table = byTable.get(1);
        assertEquals(1, table.rules().size());
        assertEquals("Copy Data", table.rules().get(0).path("ruleName").asText());
        assertEquals("{\"role\":\"Target\",\"R\":2,\"C\":3,\"kb\":{\"T\":4,\"R\":2,\"C\":3},\"kbKind\":\"SIGNOFF\"}",
                table.rules().get(0).path("parameters").get(0).toString());
        assertEquals("{\"role\":\"Source\",\"R\":2,\"kb\":{\"T\":4,\"R\":2},\"kbKind\":null}",
                table.rules().get(0).path("parameters").get(1).toString());
        assertEquals(Map.of(4, 2), table.kbTables());
    }

    @Test
    void anExtensionItemTakesTheKbCellsOfItsExampleAndAnHtmlOnlyParameterHasNoKbCell() throws Exception {
        JsonNode items = json("""
                [{"itemId": "E-1", "pass": "EXTENSION", "applied": true, "exampleItemId": "X-001", "ruleName": "Copy Data",
                  "placements": [{"key": "g0.p0.r0", "T": 2, "R": 5, "C": 3}]},
                 {"itemId": "X-003", "pass": "PLACEMENT", "applied": true, "ruleName": "Pick", "placements": [
                  {"key": "g0.p0.r0", "T": 2, "R": 6, "C": 2}]}]""");

        PlacedRules.ForTable table = PlacedRules.byTable(items, packets(), MAPPER).get(2);

        assertEquals("{\"role\":\"Target\",\"R\":5,\"C\":3,\"kb\":{\"T\":4,\"R\":2,\"C\":3},\"kbKind\":\"SIGNOFF\"}",
                table.rules().get(0).path("parameters").get(0).toString());
        assertEquals("{\"role\":\"Target\",\"R\":6,\"C\":2,\"kb\":null,\"kbKind\":\"SELECT\"}",
                table.rules().get(1).path("parameters").get(0).toString());
        assertEquals(Map.of(4, 1), table.kbTables());
    }

    @Test
    void anExtensionItemWithoutAnExampleKeepsItsPlacementWithoutAKbCell() throws Exception {
        JsonNode items = json("""
                [{"itemId": "E-9", "pass": "EXTENSION", "applied": true, "ruleName": "Copy Data",
                  "placements": [{"key": "g0.p0.r0", "T": 1, "R": 4, "C": 3}]}]""");

        PlacedRules.ForTable table = PlacedRules.byTable(items, packets(), MAPPER).get(1);

        assertEquals("{\"role\":\"\",\"R\":4,\"C\":3,\"kb\":null,\"kbKind\":null}", table.rules().get(0).path("parameters").get(0).toString());
        assertTrue(table.kbTables().isEmpty());
    }

    @Test
    void aPlacementInTwoTablesIsSplitPerTableAndAParameterWithoutALocationKeepsOnlyItsTarget() throws Exception {
        JsonNode items = json("""
                [{"itemId": "X-001", "pass": "PLACEMENT", "applied": true, "ruleName": "Copy Data", "placements": [
                   {"key": "g0.p0.r0", "T": 1, "R": 2, "C": 3}, {"key": "g9.p9.r9", "T": 3, "R": 1, "C": 1},
                   {"key": "g0.p1.r0", "T": null, "R": 1}]}]""");

        Map<Integer, PlacedRules.ForTable> byTable = PlacedRules.byTable(items, packets(), MAPPER);

        assertEquals(List.of(1, 3), List.copyOf(byTable.keySet()));
        assertEquals("{\"role\":\"\",\"R\":1,\"C\":1,\"kb\":null,\"kbKind\":null}",
                byTable.get(3).rules().get(0).path("parameters").get(0).toString());
        assertEquals(1, byTable.get(1).rules().get(0).path("parameters").size());
        assertTrue(byTable.get(3).kbTables().isEmpty());
    }
}
