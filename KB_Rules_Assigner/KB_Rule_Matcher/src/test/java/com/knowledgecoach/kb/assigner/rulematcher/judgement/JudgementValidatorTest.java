package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class JudgementValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JudgementValidator validator = new JudgementValidator(MAPPER);

    /** One target table T1 with 2 rows of 2 cells; item 1 has two keys; item 2 has a Value Source outside the KB document. */
    private static JsonNode packet() throws Exception {
        return MAPPER.readTree("""
                {"document": {"code": "X-1", "targetTablesOverview": [{"T": 1}]},
                 "targetTables": [{"T": 1, "rows": [["a", "b"], ["c", "d"]]}],
                 "items": [
                   {"itemId": "X-1-001", "ruleId": "R1", "ruleName": "Rule one",
                    "locationParameters": [{"key": "g1.p1.r0"}, {"key": "g1.p2.r0"}]},
                   {"itemId": "X-1-002", "ruleId": "R2", "ruleName": "Rule two",
                    "locationParameters": [{"key": "g1.p1.r0"}, {"key": "g1.p2.r0", "kbSourceOutsideDocument": true}]}
                 ]}""");
    }

    private static String response(String... decisions) {
        return "{\"decisions\": [" + String.join(",", decisions) + "]}";
    }

    private static String assign(String id, String... placements) {
        return "{\"itemId\": \"" + id + "\", \"verdict\": \"ASSIGN\", \"confidence\": \"HIGH\", \"placements\": ["
                + String.join(",", placements) + "]}";
    }

    private static String place(String key, int t, Integer r, Integer c) {
        return "{\"key\": \"" + key + "\", \"T\": " + t + ", \"R\": " + r + ", \"C\": " + c + "}";
    }

    @Test
    void aCompleteValidResponseHasNoErrorsAndNoFlags() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                assign("X-1-001", place("g1.p1.r0", 1, 1, 1), place("g1.p2.r0", 1, 2, 2)),
                assign("X-1-002", place("g1.p1.r0", 1, 1, 2))));
        assertTrue(outcome.ok(), outcome.errors().toString());
        assertEquals(List.of(), outcome.decisions().get(0).flags());
        assertTrue(outcome.decisions().get(0).usable());
        assertEquals("R1", outcome.decisions().get(0).decision().path("ruleId").asText());
    }

    @Test
    void aMissingOrUnknownOrRepeatedItemIsABlockingError() throws Exception {
        assertFalse(validator.validate(packet(), response(assign("X-1-001", place("g1.p1.r0", 1, 1, 1)))).ok());
        assertTrue(validator.validate(packet(), response(assign("X-1-001", place("g1.p1.r0", 1, 1, 1)))).errors().get(0)
                .contains("Items without a decision"));
        assertTrue(validator.validate(packet(), response(assign("X-9-001", place("g1.p1.r0", 1, 1, 1)))).errors().stream()
                .anyMatch(e -> e.startsWith("Unknown item")));
        String once = assign("X-1-001", place("g1.p1.r0", 1, 1, 1));
        assertTrue(validator.validate(packet(), response(once, once)).errors().stream()
                .anyMatch(e -> e.startsWith("Item decided more than once")));
    }

    @Test
    void textThatIsNotJsonIsABlockingError() throws Exception {
        assertEquals(List.of("Response is not valid JSON"), validator.validate(packet(), "not json").errors());
    }

    @Test
    void aCellThatDoesNotExistInTheTargetMakesTheDecisionUnusable() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                assign("X-1-001", place("g1.p1.r0", 1, 3, 1)), assign("X-1-002", place("g1.p1.r0", 2, 1, 1))));
        assertTrue(outcome.ok());
        assertFalse(outcome.decisions().get(0).usable());
        assertTrue(outcome.decisions().get(0).flags().contains("INVALID_CELL g1.p1.r0"));
        assertTrue(outcome.decisions().get(1).flags().contains("INVALID_CELL g1.p1.r0"));   // table 2 does not exist
    }

    @Test
    void aWholeColumnIsRowNullWithAColumnThatTheTableHas() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                assign("X-1-001", place("g1.p1.r0", 1, null, 1), place("g1.p2.r0", 1, null, 2)),
                assign("X-1-002", place("g1.p1.r0", 1, null, 3))));
        assertEquals(List.of(), outcome.decisions().get(0).flags());
        assertTrue(outcome.decisions().get(0).usable());
        assertTrue(outcome.decisions().get(1).flags().contains("INVALID_CELL g1.p1.r0"));   // the table has 2 columns
        assertFalse(outcome.decisions().get(1).usable());
    }

    @Test
    void aColumnOfATableWhoseCellsAreNotInThePacketIsAcceptedWhenItIsAtLeastTheFirst() throws Exception {
        JsonNode overviewOnly = MAPPER.readTree("""
                {"document": {"code": "X-1", "targetTablesOverview": [{"T": 1}, {"T": 2}]},
                 "targetTables": [{"T": 1, "rows": [["a", "b"]]}],
                 "items": [{"itemId": "X-1-001", "ruleId": "R1", "ruleName": "Rule one", "locationParameters": [{"key": "g1.p1.r0"}]},
                           {"itemId": "X-1-002", "ruleId": "R1", "ruleName": "Rule one", "locationParameters": [{"key": "g1.p1.r0"}]}]}""");

        JudgementValidator.Outcome outcome = validator.validate(overviewOnly, response(
                assign("X-1-001", place("g1.p1.r0", 2, null, 7)), assign("X-1-002", place("g1.p1.r0", 2, null, 0))));

        assertTrue(outcome.decisions().get(0).usable());
        assertTrue(outcome.decisions().get(1).flags().contains("INVALID_CELL g1.p1.r0"));
    }

    @Test
    void aKeyOfAnotherItemIsUnknownAndAnAssignWithoutPlacementIsUnusable() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                assign("X-1-001", place("g9.p9.r0", 1, 1, 1)), assign("X-1-002")));
        assertTrue(outcome.decisions().get(0).flags().contains("UNKNOWN_KEY g9.p9.r0"));
        assertTrue(outcome.decisions().get(1).flags().contains("ASSIGN_WITHOUT_PLACEMENT"));
        assertFalse(outcome.decisions().get(1).usable());
    }

    @Test
    void aPartialPlacementIsFlaggedAndAnOutsideSourceIsNotCountedAsMissing() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                assign("X-1-001", place("g1.p1.r0", 1, 1, 1)), assign("X-1-002", place("g1.p1.r0", 1, 1, 1))));
        assertEquals(List.of("PARTIAL_PLACEMENT g1.p2.r0"), outcome.decisions().get(0).flags());
        assertEquals(List.of("SOURCE_OUTSIDE_DOCUMENT g1.p2.r0"), outcome.decisions().get(1).flags());
        assertTrue(outcome.decisions().get(1).usable());
    }

    @Test
    void aVerdictOtherThanAssignMayNotCarryPlacements() throws Exception {
        String reject = "{\"itemId\": \"X-1-001\", \"verdict\": \"REJECT\", \"confidence\": \"LOW\", \"placements\": ["
                + place("g1.p1.r0", 1, 1, 1) + "]}";
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(reject, assign("X-1-002", place("g1.p1.r0", 1, 1, 1))));
        assertTrue(outcome.decisions().get(0).flags().contains("REJECT_WITH_PLACEMENT"));
        assertFalse(outcome.decisions().get(0).usable());
    }
}
