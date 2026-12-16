package com.knowledgecoach.kb.assigner.rulematcher.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExtensionCandidatesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Target table 1: header and six body rows (row 6 blank). KB table 1: header and four body rows, the rule on all four. */
    static JsonNode packet(int kbBodyRows) throws Exception {
        StringBuilder kb = new StringBuilder("[[\"Task\",\"Sign\"]");
        for (int i = 1; i <= kbBodyRows; i++) kb.append(",[\"Step ").append(i).append("\",\"\"]");
        kb.append("]");
        StringBuilder items = new StringBuilder();
        for (int i = 1; i <= 4; i++) {
            if (i > 1) items.append(",");
            items.append("{\"itemId\":\"X-1-00").append(i).append("\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"locationParameters\":["
                    + "{\"key\":\"g1.p1.r0\",\"role\":\"Target\",\"kbAt\":{\"T\":1,\"R\":").append(i + 1)
                    .append(",\"C\":2},\"kbRowCells\":[\"\",\"Step ").append(i).append("\"]}]}");
        }
        return MAPPER.readTree("{\"document\":{\"code\":\"X-1\",\"targetTablesOverview\":[{\"T\":1,\"rows\":7}]},"
                + "\"targetTables\":[{\"T\":1,\"rows\":[[\"Task\",\"Sign\"],[\"a\",\"\"],[\"b\",\"\"],[\"c\",\"\"],[\"d\",\"\"],[\"\",\"\"],[\"e\",\"\"]]}],"
                + "\"kbSourceTables\":[{\"kbT\":1,\"rows\":" + kb + "}],\"targetDocumentComments\":[],"
                + "\"ruleDefinitions\":{\"R1\":{\"name\":\"Sign off\"}},\"items\":[" + items + "]}");
    }

    static ObjectNode decision(String itemId, boolean usable, String verdict, String placements) throws Exception {
        return (ObjectNode) MAPPER.readTree("{\"itemId\":\"" + itemId + "\",\"verdict\":\"" + verdict + "\",\"confidence\":\"HIGH\",\"usable\":"
                + usable + ",\"placements\":" + placements + "}");
    }

    private static String place(int row, String column) {
        return "{\"key\":\"g1.p1.r0\",\"T\":1,\"R\":" + row + ",\"C\":" + column + "}";
    }

    private static List<ObjectNode> threeAssigned(boolean usable) throws Exception {
        return List.of(decision("X-1-001", usable, "ASSIGN", "[" + place(2, "2") + "]"),
                decision("X-1-002", usable, "ASSIGN", "[" + place(3, "2") + "]"),
                decision("X-1-003", usable, "ASSIGN", "[" + place(4, "2") + "]"));
    }

    private static ExtensionPlan plan(int kbBodyRows, List<ObjectNode> decisions, ExtensionConfig config) throws Exception {
        return ExtensionCandidates.generate(new ExtensionInput("X-1", List.of(packet(kbBodyRows)), decisions), config);
    }

    @Test
    void everyNonBlankUnusedRowBecomesACandidateWithTheRulesCellPattern() throws Exception {
        ExtensionPlan plan = plan(4, threeAssigned(true), ExtensionConfig.DEFAULT);
        assertEquals(2, plan.candidates().size());
        ObjectNode first = plan.candidates().get(0);
        assertEquals("X-1-X001", first.path("candId").asText());
        assertEquals("R1", first.path("ruleId").asText());
        assertEquals("Sign off", first.path("ruleName").asText());
        assertEquals(5, first.path("R").asInt());
        assertEquals("[{\"role\":\"Target\",\"C\":2}]", first.path("cells").toString());
        assertEquals("[\"d\",\"\"]", first.path("targetRowText").toString());
        assertEquals(7, plan.candidates().get(1).path("R").asInt());   // row 6 is blank, rows 2..4 are taken
        assertEquals(3, first.path("examples").size());
        assertEquals("Step 1", first.path("examples").get(0).path("kbRowLabel").asText());
        assertEquals(1, plan.grids().size());
        assertEquals("Sign off", plan.ruleDefinitions().get("R1").path("name").asText());
    }

    @Test
    void theScreeningCountsSayWhyRuleGroupsFailedOrQualified() throws Exception {
        ObjectNode qualified = plan(4, threeAssigned(true), ExtensionConfig.DEFAULT).screening();
        assertEquals(3, qualified.path("acceptedPlacements").asInt());
        assertEquals(3, qualified.path("singleRowPlacements").asInt());
        assertEquals(1, qualified.path("ruleGroups").asInt());
        assertEquals(1, qualified.path("qualifiedGroups").asInt());
        assertEquals(4, qualified.path("rowsAlreadyPlacedOrBlank").asInt(), "rows 2..4 are taken and row 6 is blank");
        assertEquals(2, qualified.path("candidateRows").asInt());
        assertEquals(0.9, qualified.path("density").asDouble());

        ObjectNode sparse = plan(8, threeAssigned(true), ExtensionConfig.DEFAULT).screening();
        assertEquals(1, sparse.path("tooSparse").asInt());
        assertEquals(0, sparse.path("qualifiedGroups").asInt());
        ObjectNode few = plan(4, threeAssigned(true), ExtensionConfig.DEFAULT.withMinKbRows(5)).screening();
        assertEquals(1, few.path("tooFewKbRows").asInt());
        ObjectNode none = plan(4, threeAssigned(false), ExtensionConfig.DEFAULT).screening();
        assertEquals(0, none.path("acceptedPlacements").asInt());
        assertEquals(0, none.path("ruleGroups").asInt());
    }

    @Test
    void decisionsThatAreNotAssignOrNotUsableAreIgnored() throws Exception {
        assertTrue(plan(4, threeAssigned(false), ExtensionConfig.DEFAULT).isEmpty());
        List<ObjectNode> rejected = List.of(decision("X-1-001", true, "REJECT", "[]"), decision("X-1-002", true, "UNCERTAIN", "[]"),
                decision("X-1-003", true, "REJECT", "[]"));
        assertTrue(plan(4, rejected, ExtensionConfig.DEFAULT).isEmpty());
    }

    @Test
    void aRuleThatTheKbCarriesOnTooFewRowsOrTooSparselyIsNotExtended() throws Exception {
        assertTrue(plan(8, threeAssigned(true), ExtensionConfig.DEFAULT).isEmpty());   // 4 of 8 body rows: density 0.57
        assertTrue(plan(4, threeAssigned(true), ExtensionConfig.DEFAULT.withMinKbRows(5)).isEmpty());
        assertEquals(2, plan(8, threeAssigned(true), ExtensionConfig.DEFAULT.withDensity(0.5)).candidates().size());
    }

    @Test
    void wholeRowPlacementsAndPlacementsOnSeveralRowsAreNotUsed() throws Exception {
        List<ObjectNode> wholeRow = List.of(decision("X-1-001", true, "ASSIGN", "[" + place(2, "null") + "]"),
                decision("X-1-002", true, "ASSIGN", "[" + place(3, "null") + "]"),
                decision("X-1-003", true, "ASSIGN", "[" + place(4, "null") + "]"));
        assertTrue(plan(4, wholeRow, ExtensionConfig.DEFAULT).isEmpty());
        List<ObjectNode> twoRows = List.of(decision("X-1-001", true, "ASSIGN", "[" + place(2, "2") + "," + place(3, "2") + "]"),
                decision("X-1-002", true, "ASSIGN", "[" + place(3, "2") + "," + place(4, "2") + "]"),
                decision("X-1-003", true, "ASSIGN", "[" + place(4, "2") + "," + place(5, "2") + "]"));
        assertTrue(plan(4, twoRows, ExtensionConfig.DEFAULT).isEmpty());
    }

    @Test
    void thePacketsHoldOnlyWhatTheChunkNeedsAndAreCappedInSize() throws Exception {
        ExtensionPlan plan = plan(4, threeAssigned(true), ExtensionConfig.DEFAULT);
        ExtensionConfig oneEach = new ExtensionConfig(0.9, 3, 3, 1);
        List<PacketSource.Chunk> chunks = new ExtensionPacketSource(plan, oneEach).chunks("X-1", null);
        assertEquals(2, chunks.size());
        assertEquals("X-1_ext_chunk01", chunks.get(0).name());
        assertEquals(List.of("X-1-X001"), chunks.get(0).itemIds());
        JsonNode packet = chunks.get(0).packet();
        assertEquals("X-1", packet.path("document").path("code").asText());
        assertEquals(1, packet.path("targetTables").size());
        assertEquals(1, packet.path("ruleDefinitions").size());
        JsonNode example = packet.path("candidates").get(0).path("examples").get(0);
        assertEquals("Step 1", example.path("kbRowLabel").asText());
        assertEquals(2, example.path("R").asInt());
        assertEquals("[\"a\",\"\"]", example.path("targetRowText").toString());
        assertTrue(!packet.path("candidates").get(0).path("examples").get(0).has("itemId"));
        List<String> all = new ArrayList<>();
        new ExtensionPacketSource(plan, ExtensionConfig.DEFAULT).chunks("X-1", null).forEach(c -> all.addAll(c.itemIds()));
        assertEquals(List.of("X-1-X001", "X-1-X002"), all);
    }

    @Test
    void theThresholdsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> new ExtensionConfig(1.5, 3, 3, 80));
        assertThrows(IllegalArgumentException.class, () -> new ExtensionConfig(0.9, 0, 3, 80));
        assertThrows(IllegalArgumentException.class, () -> new ExtensionConfig(0.9, 3, 3, 0));
    }
}
