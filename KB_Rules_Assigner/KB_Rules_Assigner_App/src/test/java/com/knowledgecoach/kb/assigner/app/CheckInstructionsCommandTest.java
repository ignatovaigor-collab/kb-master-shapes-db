package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckInstructionsCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Sign off", "descriptionText": "d", "parameterGroups": []},
                       {"ruleId": "R2", "humanReadableName": "Show Content", "descriptionText": "d", "parameterGroups": []}]}""";
    private static final String BLOCK = "Purpose: Do a thing.\n1. a\n2. b\n3. Use when asked.";

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path dir;

    private static String card(String id, String block) {
        return "## 1. Rule " + id + "\n- **Rule ID:** `" + id + "`\n- **Observed-pattern confidence:** **HIGH**"
                + "\n\n### Tier 3 additional context\n\n```text\n" + block + "\n```\n\n";
    }

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        Files.writeString(temp.resolve("Rule_Catalog.json"), CATALOG);
        writeCards(card("R1", BLOCK) + card("R2", BLOCK));
    }

    private void writeCards(String cards) throws Exception {
        Files.writeString(dir.resolve("cards.md"), "# Cards\n\n## Per-rule context segments\n\n" + cards);
    }

    private int run(String... extra) {
        String[] base = {"check-instructions", "--rule-catalog", dir.resolve("Rule_Catalog.json").toString(), "--rule-cards", dir.resolve("cards.md").toString()};
        String[] all = java.util.Arrays.copyOf(base, base.length + extra.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return Main.run(all, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private JsonNode result() throws Exception {
        String out = outBytes.toString(StandardCharsets.UTF_8);
        String line = out.lines().filter(l -> l.startsWith("RESULT ")).findFirst().orElseThrow();
        return MAPPER.readTree(line.substring("RESULT ".length()));
    }

    @Test
    void usableCardsAndPromptsAreReportedWithTheirHashes() throws Exception {
        PromptCatalog builtIn = PromptCatalog.placement(MAPPER);
        Path same = dir.resolve("same.md");
        Files.writeString(same, builtIn.systemPrompt(), StandardCharsets.UTF_8);
        Path other = dir.resolve("other.md");
        Files.writeString(other, "Another prompt.", StandardCharsets.UTF_8);

        assertEquals(0, run("--prompt-placement", same.toString(), "--prompt-extension", other.toString()));

        JsonNode result = result();
        assertTrue(result.path("ok").asBoolean());
        assertEquals(2, result.path("cards").asInt());
        assertTrue(result.path("prompts").path("PLACEMENT").path("sameAsBuiltIn").asBoolean());
        assertFalse(result.path("prompts").path("EXTENSION").path("sameAsBuiltIn").asBoolean());
        assertFalse(result.path("prompts").path("SUGGESTION").path("checked").asBoolean());
        assertEquals("Another prompt.".length(), result.path("prompts").path("EXTENSION").path("chars").asInt());
    }

    @Test
    void theMarkupPromptIsCheckedLikeTheOthers() throws Exception {
        Path same = dir.resolve("markup.md");
        Files.writeString(same, PromptCatalog.markup(MAPPER).systemPrompt(), StandardCharsets.UTF_8);
        Path blank = dir.resolve("blank.md");
        Files.writeString(blank, " ", StandardCharsets.UTF_8);

        assertEquals(0, run("--prompt-markup", same.toString()));
        assertTrue(result().path("prompts").path("MARKUP").path("sameAsBuiltIn").asBoolean());
        outBytes.reset();
        assertEquals(1, run("--prompt-markup", blank.toString()));
        assertTrue(result().path("errors").toString().contains("MARKUP prompt: the prompt is empty"));
    }

    @Test
    void aCardWithoutItsPurposeLineIsAProblemBecauseTheSuggestionIndexNeedsIt() throws Exception {
        writeCards(card("R1", BLOCK) + card("R2", "No purpose here.\n3. x"));

        assertEquals(1, run());

        JsonNode result = result();
        assertFalse(result.path("ok").asBoolean());
        assertTrue(result.path("errors").get(0).asText().contains("Purpose"), result.toString());
    }

    @Test
    void aCardForARuleOutsideTheCatalogAndABlankPromptAreProblems() throws Exception {
        writeCards(card("R1", BLOCK) + card("R9", BLOCK));
        Path blank = dir.resolve("blank.md");
        Files.writeString(blank, " ", StandardCharsets.UTF_8);

        assertEquals(1, run("--prompt-suggestion", blank.toString()));

        JsonNode errors = result().path("errors");
        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.toString().contains("not in the catalog"), errors.toString());
        assertTrue(errors.toString().contains("SUGGESTION prompt: the prompt is empty"), errors.toString());
    }
}
