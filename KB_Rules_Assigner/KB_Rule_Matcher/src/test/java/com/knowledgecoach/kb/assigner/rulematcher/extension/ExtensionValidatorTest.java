package com.knowledgecoach.kb.assigner.rulematcher.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExtensionValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ExtensionValidator validator = new ExtensionValidator(MAPPER);

    private static JsonNode packet() throws Exception {
        return MAPPER.readTree("{\"candidates\":[{\"candId\":\"X-1-X001\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"T\":1,\"R\":5,"
                + "\"cells\":[{\"role\":\"Target\",\"C\":2}]},{\"candId\":\"X-1-X002\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"T\":1,\"R\":7,"
                + "\"cells\":[{\"role\":\"Target\",\"C\":2}]}]}");
    }

    private static String decision(String id, String verdict, String evidence) {
        return "{\"candId\":\"" + id + "\",\"verdict\":\"" + verdict + "\",\"confidence\":\"HIGH\",\"evidence\":" + evidence
                + ",\"rationale\":\"r\"}";
    }

    private static String response(String... decisions) {
        return "{\"documentCode\":\"X-1\",\"decisions\":[" + String.join(",", decisions) + "]}";
    }

    @Test
    void aCompleteResponseGivesOneDecisionPerCandidateWithTheCandidatesFieldsAdded() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("X-1-X001", "ASSIGN", "[\"R5 reads like the examples\"]"), decision("X-1-X002", "REJECT", "[]")));
        assertTrue(outcome.ok(), outcome.errors().toString());
        JsonNode first = outcome.decisions().get(0).decision();
        assertEquals("X-1-X001", first.path("itemId").asText());
        assertEquals("R1", first.path("ruleId").asText());
        assertEquals(5, first.path("R").asInt());
        assertEquals("[{\"role\":\"Target\",\"C\":2}]", first.path("cells").toString());
        assertEquals(List.of(), outcome.decisions().get(0).flags());
        assertTrue(outcome.decisions().get(0).usable());
    }

    @Test
    void anAssignWithoutEvidenceIsFlaggedButKept() throws Exception {
        JudgementValidator.Outcome outcome = validator.validate(packet(), response(
                decision("X-1-X001", "ASSIGN", "[]"), decision("X-1-X002", "UNCERTAIN", "[]")));
        assertTrue(outcome.ok());
        assertEquals(List.of("ASSIGN_WITHOUT_EVIDENCE"), outcome.decisions().get(0).flags());
    }

    @Test
    void missingUnknownRepeatedAndNonJsonResponsesAreBlockingErrors() throws Exception {
        assertTrue(validator.validate(packet(), response(decision("X-1-X001", "ASSIGN", "[\"e\"]"))).errors().get(0)
                .startsWith("Candidates without a decision"));
        assertTrue(validator.validate(packet(), response(decision("X-9-X001", "ASSIGN", "[\"e\"]"))).errors().stream()
                .anyMatch(e -> e.startsWith("Unknown candidate")));
        String once = decision("X-1-X001", "ASSIGN", "[\"e\"]");
        assertTrue(validator.validate(packet(), response(once, once, decision("X-1-X002", "REJECT", "[]"))).errors().stream()
                .anyMatch(e -> e.startsWith("Candidate decided more than once")));
        assertEquals(List.of("Response is not valid JSON"), validator.validate(packet(), "nope").errors());
    }
}
