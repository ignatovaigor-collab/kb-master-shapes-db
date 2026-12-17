package com.knowledgecoach.kb.assigner.rulematcher.markup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarkupValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final MarkupValidator VALIDATOR = new MarkupValidator(MAPPER);

    /** Rows 2 to 7 are judged; row 4 shows text in column 2, row 7 is a header; a rule uses R3 C2 (KB: SIGNOFF). */
    private static JsonNode packet() throws Exception {
        return MAPPER.readTree("""
                {"document": {"code": "X-1", "T": 1, "windowId": "X-1-T01-W1", "judgeFromR": 2, "judgeToR": 7, "rowsInTable": 7},
                 "target": {"T": 1, "rows": [
                   {"R": 1, "cells": ["Question", "Answer"]}, {"R": 2, "cells": ["Q1", ""]}, {"R": 3, "cells": ["Q2", ""]},
                   {"R": 4, "cells": ["Q3", "typed"]}, {"R": 5, "cells": ["Q4", ""]}, {"R": 6, "cells": ["Q5", ""]},
                   {"R": 7, "cells": ["Part B", ""]}],
                  "rowMarkup": [{"R": 1, "type": "header"}, {"R": 7, "type": "header"}]},
                 "placedRules": [{"ruleName": "Copy", "parameters": [
                   {"role": "Target", "R": 3, "C": 2, "kb": {"T": 4, "R": 2, "C": 2}, "kbKind": "SIGNOFF"}]}],
                 "kbTables": [{"kbT": 4, "rows": [
                   {"R": 2, "level": 0, "cells": [{"C": 2, "control": {"kind": "SELECT", "multiple": false, "options": ["Yes"]}}]},
                   {"R": 3, "level": 0, "cells": [{"C": 2, "control": {"kind": "SIGNOFF"}}]}]}]}""");
    }

    private static JudgementValidator.Outcome validate(String response) throws Exception {
        return VALIDATOR.validate(packet(), response);
    }

    private static String response(String controls, String hierarchy) {
        return "{\"tables\": [{\"T\": 1, \"controls\": [" + controls + "], \"hierarchy\": [" + hierarchy + "]}]}";
    }

    private static String control(int r, int c, String kind, String clone, String confidence) {
        return "{\"R\": " + r + ", \"C\": " + c + ", \"kind\": \"" + kind + "\", \"cloneFrom\": " + clone + ", \"confidence\": \""
                + confidence + "\", \"evidence\": [\"pattern\"]}";
    }

    private static String child(int r, int parent, int level) {
        return "{\"R\": " + r + ", \"parentR\": " + parent + ", \"level\": " + level + ", \"confidence\": \"HIGH\", \"evidence\": []}";
    }

    private static JudgementValidator.Checked entry(JudgementValidator.Outcome outcome, String itemId) {
        return outcome.decisions().stream().filter(c -> itemId.equals(c.decision().path("itemId").asText())).findFirst().orElseThrow();
    }

    private static final String CLONE = "{\"kbT\": 4, \"kbR\": 2, \"kbC\": 2}";

    @Test
    void aCleanResponseGivesOneUsableDecisionPerEntryWithStableIds() throws Exception {
        JudgementValidator.Outcome outcome = validate(response(
                control(2, 2, "SELECT", CLONE, "HIGH") + "," + control(3, 2, "SIGNOFF", "null", "MEDIUM"),
                child(3, 2, 1) + "," + child(5, 3, 2)));

        assertTrue(outcome.ok());
        assertEquals(4, outcome.decisions().size());
        assertTrue(outcome.decisions().stream().allMatch(JudgementValidator.Checked::usable));
        JudgementValidator.Checked select = entry(outcome, "X-1-T01-W1.c2.2");
        assertEquals("CONTROL", select.decision().path("verdict").asText());
        assertEquals("HIGH", select.decision().path("confidence").asText());
        assertEquals("SELECT", select.decision().path("kind").asText());
        assertEquals(CLONE.replace(" ", ""), select.decision().path("cloneFrom").toString());
        assertTrue(entry(outcome, "X-1-T01-W1.c3.2").decision().path("cloneFrom").isNull());
        JudgementValidator.Checked second = entry(outcome, "X-1-T01-W1.h5");
        assertEquals("HIERARCHY", second.decision().path("verdict").asText());
        assertEquals(3, second.decision().path("parentR").asInt());
        assertEquals(2, second.decision().path("level").asInt());
    }

    @Test
    void aCellThatOnlyShowsAContentControlPlaceholderCountsAsEmpty() throws Exception {
        JsonNode packet = MAPPER.readTree("""
                {"document": {"code": "X-1", "T": 1, "windowId": "X-1-T01-W1", "judgeFromR": 2, "judgeToR": 3, "rowsInTable": 3},
                 "target": {"T": 1, "rows": [{"R": 1, "cells": ["Question", "Answer"]}, {"R": 2, "cells": ["Q1", "Choose an item"]},
                   {"R": 3, "cells": ["Q2", "< Type to add new item. >"]}], "rowMarkup": [{"R": 1, "type": "header"}]},
                 "placedRules": [], "kbTables": []}""");

        JudgementValidator.Outcome outcome = VALIDATOR.validate(packet, response(
                control(2, 2, "TEXT", "null", "HIGH") + "," + control(3, 2, "TEXT", "null", "HIGH"), ""));

        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c2.2").flags());
        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c3.2").flags());
    }

    @Test
    void aControlThatBreaksARuleIsKeptWithAFlagAndIsNotUsable() throws Exception {
        JudgementValidator.Outcome outcome = validate(response(String.join(",",
                control(1, 2, "TEXT", "null", "HIGH"),
                control(7, 2, "TEXT", "null", "HIGH"),
                control(4, 2, "TEXT", "null", "HIGH"),
                control(5, 3, "TEXT", "null", "HIGH"),
                control(5, 1, "CHECKBOX", "null", "HIGH"),
                control(6, 2, "SELECT", "null", "HIGH"),
                control(2, 2, "SELECT", "{\"kbT\": 4, \"kbR\": 3, \"kbC\": 2}", "HIGH"),
                control(2, 2, "TEXT", CLONE, "HIGH"),
                control(3, 2, "TEXT", "null", "HIGH"),
                control(5, 2, "TEXT", "null", "SURE")), ""));

        assertTrue(outcome.ok());
        assertEquals(List.of("OUT_OF_WINDOW", "CELL_HAS_TEXT"), entry(outcome, "X-1-T01-W1.c1.2").flags());
        assertEquals(List.of("HEADER_ROW"), entry(outcome, "X-1-T01-W1.c7.2").flags());
        assertEquals(List.of("CELL_HAS_TEXT"), entry(outcome, "X-1-T01-W1.c4.2").flags());
        assertEquals(List.of("INVALID_CELL"), entry(outcome, "X-1-T01-W1.c5.3").flags());
        assertEquals(List.of("CELL_HAS_TEXT", "UNKNOWN_KIND"), entry(outcome, "X-1-T01-W1.c5.1").flags());
        assertEquals(List.of("BAD_CLONE_FROM"), entry(outcome, "X-1-T01-W1.c6.2").flags());
        assertEquals(List.of("BAD_CLONE_FROM"), entry(outcome, "X-1-T01-W1.c2.2").flags());
        assertEquals(List.of("CLONE_FROM_NOT_ALLOWED", "DUPLICATE_CELL"), entry(outcome, "X-1-T01-W1.c2.2~2").flags());
        assertEquals(List.of("KIND_DIFFERS_FROM_KB SIGNOFF"), entry(outcome, "X-1-T01-W1.c3.2").flags());
        assertEquals(List.of("BAD_CONFIDENCE"), entry(outcome, "X-1-T01-W1.c5.2").flags());
        assertFalse(outcome.decisions().stream().anyMatch(JudgementValidator.Checked::usable));
    }

    @Test
    void aHierarchyEntryNeedsAnEarlierParentAndLevelOneAboveIt() throws Exception {
        JudgementValidator.Outcome outcome = validate(response("", String.join(",",
                child(3, 2, 1), child(4, 3, 3), child(5, 5, 1), child(6, 0, 1), child(1, 1, 1), child(7, 6, 1), child(3, 2, 1))));

        assertTrue(outcome.ok());
        assertEquals(List.of("DUPLICATE_ROW"), entry(outcome, "X-1-T01-W1.h3~2").flags());
        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.h3").flags());
        assertEquals(List.of("LEVEL_MISMATCH"), entry(outcome, "X-1-T01-W1.h4").flags());
        assertEquals(List.of("BAD_PARENT"), entry(outcome, "X-1-T01-W1.h5").flags());
        assertEquals(List.of("BAD_PARENT"), entry(outcome, "X-1-T01-W1.h6").flags());
        assertEquals(List.of("OUT_OF_WINDOW", "BAD_PARENT"), entry(outcome, "X-1-T01-W1.h1").flags());
        assertEquals(List.of("HEADER_ROW", "LEVEL_MISMATCH"), entry(outcome, "X-1-T01-W1.h7").flags());
    }

    @Test
    void aParentBeforeTheJudgedRowsCannotBeCheckedForItsLevelSoAnyLevelFromOneIsAccepted() throws Exception {
        ObjectNode packet = (ObjectNode) packet();
        ((ObjectNode) packet.path("document")).put("judgeFromR", 5);

        JudgementValidator.Outcome outcome = VALIDATOR.validate(packet, response("", String.join(",",
                child(6, 3, 2), child(5, 4, 1), child(7, 2, 0), child(5, 2, 1))));

        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.h6").flags());
        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.h5").flags());
        assertEquals(List.of("HEADER_ROW", "LEVEL_MISMATCH"), entry(outcome, "X-1-T01-W1.h7").flags());
        assertEquals(List.of("DUPLICATE_ROW"), entry(outcome, "X-1-T01-W1.h5~2").flags());
    }

    @Test
    void aChildOfAHeaderRowIsFlagged() throws Exception {
        JudgementValidator.Outcome outcome = validate(response("", child(3, 1, 1) + "," + child(4, 3, 1)));

        assertEquals(List.of("PARENT_IS_HEADER"), entry(outcome, "X-1-T01-W1.h3").flags());
        assertEquals(List.of("LEVEL_MISMATCH"), entry(outcome, "X-1-T01-W1.h4").flags());
    }

    @Test
    void rowOneTakesAControlUnlessTheDocumentTypesItHeader() throws Exception {
        ObjectNode untyped = (ObjectNode) packet();
        ((ObjectNode) untyped.path("document")).put("judgeFromR", 1);
        ((ArrayNode) untyped.path("target").path("rows")).set(0, MAPPER.readTree("{\"R\": 1, \"cells\": [\"Reviewer:\", \"\"]}"));
        ((ArrayNode) untyped.path("target").path("rowMarkup")).remove(0);
        ObjectNode typed = (ObjectNode) packet();
        ((ObjectNode) typed.path("document")).put("judgeFromR", 1);
        ((ArrayNode) typed.path("target").path("rows")).set(0, MAPPER.readTree("{\"R\": 1, \"cells\": [\"Reviewer:\", \"\"]}"));
        String response = response(control(1, 2, "TEXT", "null", "HIGH"), "");

        assertEquals(List.of(), entry(VALIDATOR.validate(untyped, response), "X-1-T01-W1.c1.2").flags());
        assertEquals(List.of("HEADER_ROW"), entry(VALIDATOR.validate(typed, response), "X-1-T01-W1.c1.2").flags());
    }

    private static JsonNode packetWithRuleKinds(String... rowColKind) throws Exception {
        ObjectNode packet = (ObjectNode) packet();
        for (String spec : rowColKind) {
            String[] part = spec.split(":");
            ((ArrayNode) packet.path("placedRules")).add(MAPPER.readTree("{\"ruleName\": \"Other\", \"parameters\": ["
                    + "{\"role\": \"Target\", \"R\": " + part[0] + ", \"C\": " + part[1] + ", \"kb\": null, \"kbKind\": \"" + part[2] + "\"}]}"));
        }
        return packet;
    }

    @Test
    void aGenericKbKindFromARuleSignatureAcceptsItsRefinementsAndSeveralRulesOnOneCellAcceptAnyOfTheirKinds() throws Exception {
        JudgementValidator.Outcome outcome = VALIDATOR.validate(packetWithRuleKinds("5:2:NUMBER", "6:2:TARGET", "3:2:TEXT", "2:2:NUMBER"),
                response(String.join(",",
                        control(5, 2, "NUMBER_CURRENCY", "null", "HIGH"),
                        control(6, 2, "TARGET_DRILL", "null", "HIGH"),
                        control(3, 2, "TEXT", "null", "HIGH"),
                        control(3, 2, "SIGNOFF", "null", "HIGH"),
                        control(2, 2, "TEXT", "null", "HIGH")), ""));

        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c5.2").flags());
        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c6.2").flags());
        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c3.2").flags());
        assertEquals(List.of("DUPLICATE_CELL"), entry(outcome, "X-1-T01-W1.c3.2~2").flags());
        assertEquals(List.of("KIND_DIFFERS_FROM_KB NUMBER"), entry(outcome, "X-1-T01-W1.c2.2").flags());
    }

    @Test
    void aResponseThatIsNotOneEntryForThisTableFailsTheWholeChunk() throws Exception {
        assertEquals(List.of("Response is not valid JSON"), validate("not json").errors());
        assertFalse(validate("{}").ok());
        assertFalse(validate("{\"tables\": []}").ok());
        assertFalse(validate("{\"tables\": [{\"T\": 2, \"controls\": [], \"hierarchy\": []}]}").ok());
        assertFalse(validate("{\"tables\": [{\"T\": 1, \"controls\": [], \"hierarchy\": []}, {\"T\": 1, \"controls\": [], \"hierarchy\": []}]}").ok());
        JudgementValidator.Outcome empty = validate(response("", ""));
        assertTrue(empty.ok());
        assertTrue(empty.decisions().isEmpty());
        JudgementValidator.Outcome missingLists = validate("{\"tables\": [{\"T\": 1}]}");
        assertTrue(missingLists.ok());
        assertTrue(missingLists.decisions().isEmpty());
    }

    @Test
    void aDropDownWithoutOptionsInTheKbCanStillBeCloned() throws Exception {
        JudgementValidator.Outcome outcome = validate(response(control(2, 2, "SELECT", CLONE, "MEDIUM"), ""));

        assertEquals(List.of(), entry(outcome, "X-1-T01-W1.c2.2").flags());
        assertTrue(entry(outcome, "X-1-T01-W1.c2.2").usable());
    }
}
