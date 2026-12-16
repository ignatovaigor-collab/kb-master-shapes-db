package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ControlReconcilerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ControlReconciler reconciler = new ControlReconciler(MAPPER);

    private static ArrayNode items(String... items) throws Exception {
        return (ArrayNode) MAPPER.readTree("[" + String.join(",", items) + "]");
    }

    private static String item(String id, String pass, boolean applied, String extra, String placements) {
        return "{\"itemId\":\"" + id + "\",\"pass\":\"" + pass + "\",\"ruleId\":\"R1\",\"applied\":" + applied + extra
                + ",\"placements\":" + placements + "}";
    }

    private static String cell(int row, int col) {
        return "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":" + row + ",\"C\":" + col + "}]";
    }

    private static JsonNode location(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, List<JsonNode>> parameters(String itemId, String... locations) {
        return Map.of(itemId, java.util.Arrays.stream(locations).map(ControlReconcilerTest::location).toList());
    }

    private static String target(String control) {
        return "{\"key\":\"g0.p0.r0\",\"role\":\"Target\",\"kbControl\":" + control + "}";
    }

    @Test
    void anAppliedPlacementOnAKbControlCellNeedsThatKindOfControl() throws Exception {
        ArrayNode result = reconciler.reconcile(items(item("I1", "PLACEMENT", true, "", cell(2, 3))),
                parameters("I1", target("{\"type\":\"date\"}")));

        assertEquals(1, result.size());
        JsonNode entry = result.get(0);
        assertEquals(2, entry.path("R").asInt());
        assertEquals(3, entry.path("C").asInt());
        assertEquals("DATE", entry.path("kind").asText());
        assertEquals("REQUIRED", entry.path("status").asText());
        assertEquals("Target", entry.path("sources").get(0).path("role").asText());
        assertEquals("I1", entry.path("sources").get(0).path("itemId").asText());
    }

    @Test
    void aParameterWhoseKbCellHasNoControlAndItemsNotAppliedGiveNoEntry() throws Exception {
        ArrayNode result = reconciler.reconcile(items(
                item("I1", "PLACEMENT", true, "", cell(2, 1)), item("I2", "PLACEMENT", false, "", cell(3, 3))),
                Map.of("I1", List.of(location("{\"key\":\"g0.p0.r0\",\"role\":\"Reference\",\"kbControl\":null}")),
                        "I2", List.of(location(target("{\"type\":\"text\"}")))));

        assertEquals(0, result.size());
    }

    @Test
    void theExpectedSignatureOfAParameterWithoutCoordinatesIsUsed() throws Exception {
        ArrayNode result = reconciler.reconcile(items(item("I1", "PLACEMENT", true, "", cell(2, 3))),
                parameters("I1", "{\"key\":\"g0.p0.r0\",\"role\":\"Target\",\"kbAt\":null,\"kbExpectedControl\":\"signoff:abc\"}"));

        assertEquals("SIGNOFF", result.get(0).path("kind").asText());
    }

    @Test
    void anExtensionTakesTheControlOfTheItemItCopiedItsPlacementsFrom() throws Exception {
        ArrayNode result = reconciler.reconcile(items(item("X1", "EXTENSION", true, ",\"exampleItemId\":\"I1\"", cell(7, 3))),
                parameters("I1", target("{\"type\":\"multiSelect\"}")));

        assertEquals(1, result.size());
        assertEquals("SELECT", result.get(0).path("kind").asText());
        assertTrue(result.get(0).path("multiple").asBoolean());
        assertEquals("multiSelect", result.get(0).path("kbTypes").get(0).asText());
    }

    @Test
    void twoKindsOnOneCellAreAConflictWithNoKind() throws Exception {
        ArrayNode result = reconciler.reconcile(items(
                item("I1", "PLACEMENT", true, "", cell(2, 3)), item("I2", "PLACEMENT", true, "", cell(2, 3))),
                Map.of("I1", List.of(location(target("{\"type\":\"text\"}"))), "I2", List.of(location(target("{\"type\":\"date\"}")))));

        assertEquals(1, result.size());
        assertEquals("CONFLICT", result.get(0).path("status").asText());
        assertTrue(result.get(0).path("kind").isNull());
        assertEquals(2, result.get(0).path("sources").size());
    }

    @Test
    void aSameKindOnOneCellIsOneEntryAndAWholeRowPlacementGivesNone() throws Exception {
        ArrayNode result = reconciler.reconcile(items(
                item("I1", "PLACEMENT", true, "", cell(2, 3)), item("I2", "PLACEMENT", true, "", cell(2, 3)),
                item("I3", "PLACEMENT", true, "", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":4,\"C\":null}]")),
                Map.of("I1", List.of(location(target("{\"type\":\"text\"}"))), "I2", List.of(location(target("{\"type\":\"text\"}"))),
                        "I3", List.of(location(target("{\"type\":\"text\"}")))));

        assertEquals(1, result.size());
        assertEquals("TEXT", result.get(0).path("kind").asText());
        assertEquals(2, result.get(0).path("sources").size());
        assertFalse(result.get(0).path("multiple").asBoolean());
    }

    @Test
    void oneItemWithPlacementsOnDifferentCellsGivesAnEntryForEach() throws Exception {
        ArrayNode result = reconciler.reconcile(items(item("I1", "PLACEMENT", true, "",
                "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":3},{\"key\":\"g0.p1.r0\",\"T\":1,\"R\":2,\"C\":4}]")),
                parameters("I1", target("{\"type\":\"text\"}"),
                        "{\"key\":\"g0.p1.r0\",\"role\":\"cell\",\"kbControl\":{\"type\":\"singleSelect\"}}"));

        assertEquals(2, result.size());
        assertEquals("TEXT", result.get(0).path("kind").asText());
        assertEquals("Target", result.get(0).path("sources").get(0).path("role").asText());
        assertEquals("SELECT", result.get(1).path("kind").asText());
        assertEquals("cell", result.get(1).path("sources").get(0).path("role").asText());
    }

    @Test
    void anUnknownKbTypeKeepsItsNameAndAHiddenInputGivesNoEntry() throws Exception {
        ArrayNode checkbox = reconciler.reconcile(items(item("I1", "PLACEMENT", true, "", cell(2, 3))),
                parameters("I1", target("{\"type\":\"checkbox\"}")));
        ArrayNode hidden = reconciler.reconcile(items(item("I1", "PLACEMENT", true, "", cell(2, 3))),
                parameters("I1", target("{\"type\":\"hidden\"}")));

        assertEquals("CHECKBOX", checkbox.get(0).path("kind").asText());
        assertEquals(0, hidden.size());
    }

    @Test
    void singleAndMultiSelectOnOneCellAreOneSelectEntryNotAConflict() throws Exception {
        ArrayNode result = reconciler.reconcile(items(
                item("I1", "PLACEMENT", true, "", cell(2, 3)), item("I2", "PLACEMENT", true, "", cell(2, 3))),
                Map.of("I1", List.of(location(target("{\"type\":\"singleSelect\"}"))),
                        "I2", List.of(location(target("{\"type\":\"multiSelect\"}")))));

        assertEquals(1, result.size());
        assertEquals("REQUIRED", result.get(0).path("status").asText());
        assertEquals("SELECT", result.get(0).path("kind").asText());
        assertTrue(result.get(0).path("multiple").asBoolean());
        assertEquals(2, result.get(0).path("kbTypes").size());
    }

    @Test
    void anExtensionWithoutAUsableExampleOrNotAppliedGivesNoEntry() throws Exception {
        ArrayNode result = reconciler.reconcile(items(
                item("X1", "EXTENSION", true, ",\"exampleItemId\":\"MISSING\"", cell(7, 3)),
                item("X2", "EXTENSION", false, ",\"exampleItemId\":\"I1\"", cell(8, 3))),
                parameters("I1", target("{\"type\":\"text\"}")));

        assertEquals(0, result.size());
    }
}
