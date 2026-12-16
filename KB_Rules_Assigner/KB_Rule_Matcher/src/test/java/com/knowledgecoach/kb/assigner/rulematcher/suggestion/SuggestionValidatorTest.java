package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.util.List;
import org.junit.jupiter.api.Test;

class SuggestionValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final SuggestionValidator validator = new SuggestionValidator(MAPPER);

    private static JsonNode packet() throws Exception {
        return MAPPER.readTree("{\"candidates\":[{\"candId\":\"T1\",\"T\":1},{\"candId\":\"T2\",\"T\":2}],"
                + "\"ruleIndex\":[{\"ruleId\":\"R1\",\"name\":\"Show Content\"},{\"ruleId\":\"R2\",\"name\":\"Copy Data\"},"
                + "{\"ruleId\":\"R3\",\"name\":\"Flow Data\"},{\"ruleId\":\"R4\",\"name\":\"Hide Content\"}]}");
    }

    private static String suggestion(String ruleId, String confidence, String evidence) {
        return "{\"ruleId\":\"" + ruleId + "\",\"confidence\":\"" + confidence + "\",\"evidence\":" + evidence + ",\"rationale\":\"r\"}";
    }

    private static String decision(String id, String... suggestions) {
        return "{\"candId\":\"" + id + "\",\"suggestions\":[" + String.join(",", suggestions) + "]}";
    }

    private static String response(String... decisions) {
        return "{\"documentCode\":\"X-1\",\"decisions\":[" + String.join(",", decisions) + "]}";
    }

    @Test
    void aCompleteResponseGivesOneDecisionPerTableWithRuleNamesAndTheStrongestConfidence() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("T1", suggestion("R1", "LOW", "[\"T1 R2\"]"), suggestion("R2", "HIGH", "[\"T1 R3\"]")), decision("T2")));
        assertTrue(outcome.ok(), outcome.errors().toString());
        JsonNode first = outcome.decisions().get(0).decision();
        assertEquals("T1", first.path("itemId").asText());
        assertEquals(1, first.path("T").asInt());
        assertEquals("SUGGEST", first.path("verdict").asText());
        assertEquals("HIGH", first.path("confidence").asText());
        assertEquals("Show Content", first.path("suggestions").get(0).path("ruleName").asText());
        assertEquals(List.of(), outcome.decisions().get(0).flags());
        JsonNode second = outcome.decisions().get(1).decision();
        assertEquals("NONE", second.path("verdict").asText());
        assertEquals("NONE", second.path("confidence").asText());
        assertEquals(0, second.path("suggestions").size());
        assertTrue(outcome.decisions().get(1).usable());
    }

    @Test
    void aTableWithoutADecisionAnUnknownTableAndARepeatedTableAreBlockingErrors() throws Exception {
        assertTrue(validator.validate(packet(), response(decision("T1"))).errors().get(0).startsWith("Tables without a decision"));
        assertTrue(validator.validate(packet(), response(decision("T1"), decision("T2"), decision("T9"))).errors().stream()
                .anyMatch(e -> e.startsWith("Unknown table")));
        assertTrue(validator.validate(packet(), response(decision("T1"), decision("T1"), decision("T2"))).errors().stream()
                .anyMatch(e -> e.startsWith("Table decided more than once")));
        assertFalse(validator.validate(packet(), "not json").ok());
    }

    @Test
    void aRuleOutsideTheIndexIsABlockingError() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("T1", suggestion("R9", "HIGH", "[\"e\"]")), decision("T2")));
        assertEquals(List.of("Table T1 suggests rule R9, which is not in the rule index"), outcome.errors());
    }

    @Test
    void aRepeatedRuleOnATableIsDroppedAndFlagged() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("T1", suggestion("R1", "HIGH", "[\"e\"]"), suggestion("R1", "LOW", "[\"e\"]")), decision("T2")));
        assertTrue(outcome.ok());
        assertEquals(1, outcome.decisions().get(0).decision().path("suggestions").size());
        assertEquals(List.of("DUPLICATE_RULE_ON_TABLE"), outcome.decisions().get(0).flags());
    }

    @Test
    void aRuleAlreadyPlacedOnThatTableIsDroppedAndFlaggedButStaysOpenForOtherTables() throws Exception {
        JsonNode packet = MAPPER.readTree("{\"candidates\":[{\"candId\":\"T1\",\"T\":1},{\"candId\":\"T2\",\"T\":2}],"
                + "\"alreadyPlaced\":[{\"T\":1,\"rules\":[{\"ruleId\":\"R1\",\"ruleName\":\"Show Content\",\"count\":4}]}],"
                + "\"ruleIndex\":[{\"ruleId\":\"R1\",\"name\":\"Show Content\"},{\"ruleId\":\"R2\",\"name\":\"Copy Data\"}]}");
        JudgementValidator.Outcome outcome = validator.validate(packet, response(
                decision("T1", suggestion("R1", "HIGH", "[\"e\"]"), suggestion("R2", "HIGH", "[\"e\"]")),
                decision("T2", suggestion("R1", "HIGH", "[\"e\"]"))));
        assertTrue(outcome.ok(), outcome.errors().toString());
        JsonNode first = outcome.decisions().get(0).decision();
        assertEquals(1, first.path("suggestions").size());
        assertEquals("R2", first.path("suggestions").get(0).path("ruleId").asText());
        assertEquals(List.of("ALREADY_PLACED_ON_TABLE"), outcome.decisions().get(0).flags());
        assertEquals("R1", outcome.decisions().get(1).decision().path("suggestions").get(0).path("ruleId").asText());
        assertEquals(List.of(), outcome.decisions().get(1).flags());
    }

    @Test
    void aRuleCoveredByAPlacedPartnerIsLeftOutAndKeptForTheReviewer() throws Exception {
        JsonNode packet = MAPPER.readTree("{\"candidates\":[{\"candId\":\"T1\",\"T\":1}],"
                + "\"alreadyPlaced\":[{\"T\":1,\"rules\":[{\"ruleId\":\"R1\",\"ruleName\":\"Show Content\",\"count\":4},"
                + "{\"ruleId\":\"R2\",\"ruleName\":\"Copy Data\",\"count\":0,\"coveredBy\":\"Show Content\"}]}],"
                + "\"ruleIndex\":[{\"ruleId\":\"R1\",\"name\":\"Show Content\"},{\"ruleId\":\"R2\",\"name\":\"Copy Data\"},"
                + "{\"ruleId\":\"R3\",\"name\":\"Flow Data\"}]}");
        JudgementValidator.Outcome outcome = validator.validate(packet, response(
                decision("T1", suggestion("R2", "HIGH", "[\"T1 R2\"]"), suggestion("R3", "MEDIUM", "[\"T1 R3\"]"))));
        assertTrue(outcome.ok(), outcome.errors().toString());
        JsonNode d = outcome.decisions().get(0).decision();
        assertEquals(1, d.path("suggestions").size());
        assertEquals("R3", d.path("suggestions").get(0).path("ruleId").asText());
        JsonNode left = d.path("suppressed").get(0);
        assertEquals("FAMILY_COVERED", left.path("reason").asText());
        assertEquals("Copy Data", left.path("ruleName").asText());
        assertEquals("Show Content", left.path("coveredBy").asText());
        assertEquals("T1 R2", left.path("evidence").get(0).asText());
        assertEquals(List.of(), outcome.decisions().get(0).flags(), "a covered rule adds no flag");
    }

    private static String evidence(String... items) throws Exception {
        return MAPPER.writeValueAsString(List.of(items));
    }

    @Test
    void aGatedRuleNeedsAQuotedAuthorCommentAndOrdinaryRulesDoNot() throws Exception {
        JsonNode packet = MAPPER.readTree("{\"candidates\":[{\"candId\":\"T1\",\"T\":1},{\"candId\":\"T2\",\"T\":2},{\"candId\":\"T3\",\"T\":3}],"
                + "\"targetDocumentComments\":[{\"at\":{\"T\":1,\"R\":1,\"C\":2},\"type\":\"rule\","
                + "\"text\":\"When any step is not signed off, a diagnostic should be generated.\"}],"
                + "\"ruleIndex\":[{\"ruleId\":\"R1\",\"name\":\"Show Content\"},{\"ruleId\":\"R5\",\"name\":\"Sign Off Missing (Table)\"}]}");
        var filters = MAPPER.createObjectNode().put("families", "abc").put("commentGate", true);
        SuggestionValidator gate = new SuggestionValidator(MAPPER, java.util.Set.of("R5"), filters);
        JudgementValidator.Outcome outcome = gate.validate(packet, response(
                decision("T1", suggestion("R5", "HIGH", evidence("Comment at T1 R1 C2: \"When any step is not signed off, a diagnostic should be generated.\""))),
                decision("T2", suggestion("R5", "MEDIUM", evidence("T2 R1 C2: \"Performed By (N/A)\"")), suggestion("R1", "MEDIUM", evidence("T2 R2"))),
                decision("T3", suggestion("R5", "HIGH", evidence("Comment at T1 R1 C2: \"When any step is not signed ... diagnostic should be generated\"")))));
        assertTrue(outcome.ok(), outcome.errors().toString());
        assertEquals("R5", outcome.decisions().get(0).decision().path("suggestions").get(0).path("ruleId").asText(), "a quoted comment is enough");
        JsonNode second = outcome.decisions().get(1).decision();
        assertEquals(1, second.path("suggestions").size(), "the ordinary rule stays");
        assertEquals("R1", second.path("suggestions").get(0).path("ruleId").asText());
        assertEquals("NO_COMMENT_EVIDENCE", second.path("suppressed").get(0).path("reason").asText());
        assertEquals("MEDIUM", second.path("suppressed").get(0).path("confidence").asText());
        assertEquals("R5", outcome.decisions().get(2).decision().path("suggestions").get(0).path("ruleId").asText(), "a quote cut at ... still matches");
        assertEquals("abc", second.path("filters").path("families").asText());
        assertFalse(outcome.decisions().get(0).decision().has("suppressed"));
    }

    @Test
    void aSuggestionWithoutEvidenceAndMoreThanThreeSuggestionsAreFlaggedButKept() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("T1", suggestion("R1", "HIGH", "[]"), suggestion("R2", "MEDIUM", "[\"e\"]"),
                        suggestion("R3", "LOW", "[\"e\"]"), suggestion("R4", "LOW", "[\"e\"]")), decision("T2")));
        assertTrue(outcome.ok());
        assertEquals(4, outcome.decisions().get(0).decision().path("suggestions").size());
        assertEquals(List.of("SUGGESTION_WITHOUT_EVIDENCE", "TOO_MANY_SUGGESTIONS"), outcome.decisions().get(0).flags());
    }
}
