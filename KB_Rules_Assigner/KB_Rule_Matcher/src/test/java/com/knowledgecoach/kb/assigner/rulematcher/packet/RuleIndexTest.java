package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleIndexTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Rule one", "descriptionText": "d", "parameterGroups": []},
                       {"ruleId": "R2", "humanReadableName": "Rule two", "descriptionText": "d", "parameterGroups": []}]}""";
    private static final String HEAD = "# Cards\n\n## Per-rule context segments\n\n";

    @TempDir
    Path dir;

    private static String card(String id, String observed, String block) {
        return "## 1. Rule " + id + "\n- **Rule ID:** `" + id + "`\n"
                + (observed == null ? "" : "- **Observed-pattern confidence:** **" + observed + "**\n")
                + "\n### Tier 3 additional context\n\n```text\n" + block + "\n```\n\n";
    }

    private static final String BLOCK = """
            RULE CONTEXT - Rule
            Purpose: Show the content when a condition is met.

            Decision checklist (inferred guidance):
            1. Establish the behavior.
            2. Localize the objects.
            3. Use when an explicit condition makes a region visible.
            4. Confirm the direction.""";

    private RuleIndex index(String cards) throws Exception {
        Files.writeString(dir.resolve("catalog.json"), CATALOG);
        Files.writeString(dir.resolve("cards.md"), cards);
        return RuleIndex.load(MAPPER, dir.resolve("catalog.json"), dir.resolve("cards.md"));
    }

    @Test
    void eachEntryHoldsTheCatalogNameThePurposeLineAndChecklistItemThree() throws Exception {
        RuleIndex index = index((HEAD + card("R1", "HIGH", BLOCK) + card("R2", null, BLOCK)).replace("\n", "\r\n"));
        assertEquals(2, index.entries().size());
        RuleIndex.Entry first = index.entries().get(0);
        assertEquals("R1", first.ruleId());
        assertEquals("Rule one", first.name());
        assertEquals("HIGH", first.observed());
        assertEquals("Show the content when a condition is met.", first.purpose());
        assertEquals("Use when an explicit condition makes a region visible.", first.useWhen());
        assertNull(index.entries().get(1).observed());
    }

    @Test
    void theSameCardsGiveTheSameHashAndChangedCardsGiveAnotherOne() throws Exception {
        String cards = HEAD + card("R1", "HIGH", BLOCK) + card("R2", "LOW", BLOCK);
        String hash = index(cards).sourceSha256();
        assertEquals(hash, index(cards.replace("\n", "\r\n")).sourceSha256());
        assertTrue(!hash.equals(index(cards + " ").sourceSha256()));
    }

    @Test
    void aCardWithoutPurposeOrItemThreeFailsTheBuild() {
        assertTrue(assertThrows(IOException.class, () -> index(HEAD + card("R1", "HIGH", "No purpose here\n3. x") + card("R2", "HIGH", BLOCK)))
                .getMessage().contains("has no Purpose line"));
        assertTrue(assertThrows(IOException.class, () -> index(HEAD + card("R1", "HIGH", "Purpose: p\n1. x") + card("R2", "HIGH", BLOCK)))
                .getMessage().contains("has no RULE GUIDANCE bullet or checklist item 3"));
    }

    @Test
    void aGuidanceSectionCardGivesItsFirstBulletAsTheUseWhenLine() throws Exception {
        String v2 = "RULE CONTEXT - Rule\nPurpose: Show the content.\n\nRULE GUIDANCE\n- Use when a condition makes a region visible.\n- Confirm the direction.";
        RuleIndex.Entry entry = index(HEAD + card("R1", "HIGH", v2) + card("R2", "HIGH", BLOCK)).entries().get(0);
        assertEquals("Use when a condition makes a region visible.", entry.useWhen());
    }

    @Test
    void theOfferedRulesFollowTheObservedConfidenceAndTheExclusionsAndTheJsonHidesTheLabel() throws Exception {
        RuleIndex index = index(HEAD + card("R1", "HIGH", BLOCK) + card("R2", "LOW", BLOCK));
        assertEquals(1, index.offered(Set.of("HIGH", "MEDIUM"), Set.of()).size());
        assertEquals(0, index.offered(Set.of("HIGH", "MEDIUM"), Set.of("R1")).size());
        assertEquals(2, index.offered(Set.of("HIGH", "LOW"), Set.of()).size());
        ArrayNode json = RuleIndex.toJson(MAPPER, index.offered(Set.of("HIGH"), Set.of()));
        assertEquals("[{\"ruleId\":\"R1\",\"name\":\"Rule one\",\"purpose\":\"Show the content when a condition is met.\","
                + "\"useWhen\":\"Use when an explicit condition makes a region visible.\"}]", json.toString());
    }
}
