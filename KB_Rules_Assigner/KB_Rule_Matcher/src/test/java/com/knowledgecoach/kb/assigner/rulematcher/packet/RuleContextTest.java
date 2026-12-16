package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleContextTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Rule one", "descriptionText": "d", "parameterGroups": []},
                       {"ruleId": "R2", "humanReadableName": "Rule two", "descriptionText": "d", "parameterGroups": []}]}""";
    private static final String HEAD = "# Cards\n\n## Global\n\nNever sent.\n\n## Per-rule context segments\n\n";
    private static final String TEXT = """
            RULE CONTEXT - Rule one (R1)

            Binding and placement (documented CMS authoring):
            - Bind `Target` to the row.""";

    @TempDir
    Path dir;

    private static String card(int n, String id, String beforeBlock, String text, String afterBlock) {
        return "## " + n + ". Rule " + id + "\n- **Rule ID:** `" + id + "`\n- **Detector status:** `A / STRUCTURAL` - x\n"
                + "- **Observed-pattern confidence:** **HIGH**\n- **Inferred-human-reasoning confidence:** **LOW**\n"
                + beforeBlock + "\n### Tier 3 additional context\n\n```text\n" + text + "\n```\n" + afterBlock + "\n";
    }

    private Map<String, ObjectNode> parse(String markdown, String... ids) throws IOException {
        Files.writeString(dir.resolve("catalog.json"), CATALOG);
        Files.writeString(dir.resolve("cards.md"), markdown, StandardCharsets.UTF_8);
        return new RuleContext(MAPPER, dir.resolve("catalog.json"), dir.resolve("cards.md")).forRules(Set.of(ids));
    }

    private void rejects(String markdown, String message) {
        IOException e = assertThrows(IOException.class, () -> parse(markdown, "R1"));
        assertTrue(e.getMessage().contains(message), e.getMessage());
    }

    @Test
    void onlyTheTier3BlockReachesTheRuleDefinitionAndNoHeaderLabel() throws Exception {
        String cards = HEAD + card(1, "R1", "\n### Section inclusion decision\n\n| a | b |\n", TEXT,
                "\nAuthoring source: [Doc](https://example.test).");
        ObjectNode r1 = parse(cards.replace("\n", "\r\n"), "R1").get("R1");
        assertEquals(TEXT, r1.path("tier3").asText());
        for (String label : new String[] {"observedPatternConfidence", "inferredReasoningConfidence", "detectorStatus"}) {
            assertTrue(r1.path(label).isMissingNode(), label);
        }
    }

    @Test
    void theRuleDefinitionStatesWhetherEachParameterGroupIsRequired() throws Exception {
        String catalog = """
                {"rules": [{"ruleId": "R1", "humanReadableName": "Rule one", "descriptionText": "d", "parameterGroups": [
                  {"name": "Conditions", "canRepeat": true, "minOccurrences": 0, "parameters": [{"parameterName": "cell"}]},
                  {"canRepeat": false, "minOccurrences": 1, "parameters": [{"parameterName": "Target"}]},
                  {"canRepeat": false, "parameters": [{"parameterName": "Extra"}]}]}]}""";
        Files.writeString(dir.resolve("catalog.json"), catalog);
        Files.writeString(dir.resolve("cards.md"), HEAD + card(1, "R1", "", TEXT, ""), StandardCharsets.UTF_8);
        JsonNode parameters = new RuleContext(MAPPER, dir.resolve("catalog.json"), dir.resolve("cards.md"))
                .forRules(Set.of("R1")).get("R1").path("parameters");
        assertEquals(false, parameters.get(0).path("groupRequired").asBoolean(true));
        assertEquals(true, parameters.get(1).path("groupRequired").asBoolean(false));
        assertEquals(true, parameters.get(2).path("groupRequired").asBoolean(false));
    }

    @Test
    void theRuleCardInstructionsHeadingIsReadLikeTheOlderTier3Heading() throws Exception {
        String cards = HEAD + card(1, "R1", "", TEXT, "").replace("### Tier 3 additional context", "### Rule Card Instructions");
        assertEquals(TEXT, parse(cards, "R1").get("R1").path("tier3").asText());
    }

    @Test
    void aCardWithoutItsTier3BlockIsRejectedInsteadOfSentEmpty() {
        rejects(HEAD + "## 1. Rule R1\n- **Rule ID:** `R1`\n\n### Tier 3 additional context\n\nnone\n", "has no ```text block");
    }

    @Test
    void textOutsideTheBlockWouldNeverBeSentSoItIsRejected() {
        rejects(HEAD + card(1, "R1", "\n### Binding\n\nExtra guidance.\n", TEXT, ""), "section \"Binding\" that is never sent");
        rejects(HEAD + card(1, "R1", "", TEXT, "\nExtra guidance after the block."), "text after its Tier 3 block");
        rejects(HEAD + card(1, "R1", "\n```\nnote\n```\n", TEXT, ""), "exactly one code fence");
    }

    @Test
    void aCardNeedsItsRuleIdAndEachRuleIsDefinedOnce() {
        rejects(HEAD + "## 1. Nameless\n\n### Tier 3 additional context\n\n```text\nx\n```\n", "has no Rule ID");
        rejects(HEAD + card(1, "R1", "", TEXT, "") + card(2, "R1", "", TEXT, ""), "repeats rule R1");
    }

    @Test
    void theFileMustHoldTheSegmentsHeadingAndNothingBeforeTheFirstCard() {
        rejects("# Cards\n\n## 1. Rule R1\n- **Rule ID:** `R1`\n", "no \"## Per-rule context segments\" heading");
        rejects(HEAD + "A note.\n\n" + card(1, "R1", "", TEXT, ""), "before the first rule card");
        rejects(HEAD, "hold no card");
    }

}
