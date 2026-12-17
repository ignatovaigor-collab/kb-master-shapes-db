package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class AgreementTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    @Test
    void theSameCellsUnderTheSameKeysAgree() throws Exception {
        JsonNode model = json("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":3},{\"key\":\"g1.p1.r0\",\"T\":1,\"R\":2,\"C\":null}]");
        JsonNode engine = json("[{\"key\":\"g1.p1.r0\",\"T\":1,\"R\":2,\"C\":null},{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":3}]");

        assertEquals(Agreement.AGREE, Agreement.of("ASSIGN", model, engine));
    }

    @Test
    void aDifferentCellOrAMissingKeyIsADisagreement() throws Exception {
        JsonNode model = json("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":3}]");

        assertEquals(Agreement.DISAGREE, Agreement.of("ASSIGN", model, json("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":4}]")));
        assertEquals(Agreement.DISAGREE, Agreement.of("ASSIGN", model, json("[{\"key\":\"g1.p0.r0\",\"T\":2,\"R\":2,\"C\":3}]")));
        assertEquals(Agreement.DISAGREE, Agreement.of("ASSIGN", model, json("[{\"key\":\"g1.p9.r0\",\"T\":1,\"R\":2,\"C\":3}]")));
        assertEquals(Agreement.DISAGREE, Agreement.of("ASSIGN", model, json("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":null}]")),
                "a row is not a cell");
    }

    @Test
    void aKeyOnlyTheModelPlacedIsNotADisagreement() throws Exception {
        JsonNode model = json("[{\"key\":\"g0.p0.r0\",\"T\":2,\"R\":6,\"C\":2},{\"key\":\"g1.p0.r0\",\"T\":3,\"R\":13,\"C\":null}]");
        JsonNode engine = json("[{\"key\":\"g0.p0.r0\",\"T\":2,\"R\":6,\"C\":2}]");

        assertEquals(Agreement.AGREE, Agreement.of("ASSIGN", model, engine), "the engine does not place a target row");
        assertEquals(Agreement.DISAGREE, Agreement.of("ASSIGN", model, json("[{\"key\":\"g0.p0.r0\",\"T\":2,\"R\":7,\"C\":2}]")));
    }

    @Test
    void withoutAnEngineAnswerTheModelIsAlone() throws Exception {
        assertEquals(Agreement.LLM_ONLY, Agreement.of("ASSIGN", json("[{\"key\":\"k\",\"T\":1,\"R\":1,\"C\":1}]"), json("[]")));
    }

    @Test
    void aRefusalIsComparedOnlyWithWhetherTheEngineProposedSomething() throws Exception {
        JsonNode engine = json("[{\"key\":\"k\",\"T\":1,\"R\":1,\"C\":1}]");

        assertEquals(Agreement.ENGINE_ONLY, Agreement.of("REJECT", json("[]"), engine));
        assertEquals(Agreement.NONE, Agreement.of("UNCERTAIN", json("[]"), json("[]")));
    }
}
