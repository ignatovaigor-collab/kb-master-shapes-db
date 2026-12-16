package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuggestCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ENRICHED = """
            {"document": {"id": "X-1"},
             "html_objects": [
               {"id": "t1", "tag": "TABLE", "document_order": 1, "attributes": {"data-table-update": ""}},
               {"id": "r11", "tag": "TR", "parent_id": "t1", "document_order": 2},
               {"id": "c111", "tag": "TD", "parent_id": "r11", "document_order": 3},
               {"id": "x111", "tag": "SPAN", "parent_id": "c111", "document_order": 4, "node_value": "Question"}
             ]}""";
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Sign off", "descriptionText": "d", "parameterGroups": []},
                       {"ruleId": "R2", "humanReadableName": "Show Content", "descriptionText": "d", "parameterGroups": []}]}""";
    private static final String BLOCK = "Purpose: Do a thing.\n1. a\n2. b\n3. Use when asked.";

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path runDb;
    private Path dir;
    private JudgementStore store;

    private static String card(String id, String observed) {
        return "## 1. Rule " + id + "\n- **Rule ID:** `" + id + "`\n- **Observed-pattern confidence:** **" + observed
                + "**\n\n### Tier 3 additional context\n\n```text\n" + BLOCK + "\n```\n\n";
    }

    /** A finished placement job of run r1 (document X-1) that judged one rule, R1, on table 1. */
    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        runDb = temp.resolve("runs.db");
        RunDatabase database = RunDatabase.open(runDb);
        store = new JudgementStore(database, MAPPER);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
        }
        Files.writeString(temp.resolve("X-1_enriched.json"), ENRICHED);
        Files.writeString(temp.resolve("Rule_Catalog.json"), CATALOG);
        writeCards(card("R1", "HIGH") + card("R2", "HIGH"));
        store.createJob("fj-base", "X-1 only", "kz-2", "h", "m", "e", "PLACEMENT", null);
        store.putDocument("fj-base", "X-1", 1, "r1", 5L, "CONFIRMED", "RUNNING", 1, 1, null);
        JsonNode d = MAPPER.readTree("{\"itemId\":\"X-1-001\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"verdict\":\"ASSIGN\","
                + "\"confidence\":\"HIGH\",\"placements\":[{\"key\":\"g1.p1.r0\",\"T\":1,\"R\":2,\"C\":2}]}");
        store.saveChunk(new JudgementStore.ChunkRecord("fj-base", "X-1", 1, "X-1_kz_chunk01", "hash", 1, "DONE", 1, "stop", 1, 1, 0, 1, 200,
                null, null, "{}", "{}"), List.of(new JudgementValidator.Checked(d, List.of(), true)));
        store.chunkDone("fj-base", "X-1", 1);
        store.setDocumentStatus("fj-base", "X-1", 1, "DONE", null);
        store.finishJob("fj-base", "DONE");
    }

    private void writeCards(String cards) throws Exception {
        Files.writeString(dir.resolve("cards.md"), "# Cards\n\n## Per-rule context segments\n\n" + cards);
    }

    private String[] args(String... extra) {
        String[] base = {"suggest", "--run-db", runDb.toString(), "--run-id", "r1", "--target", dir.resolve("X-1_enriched.json").toString(),
                "--rule-catalog", dir.resolve("Rule_Catalog.json").toString(), "--rule-cards", dir.resolve("cards.md").toString()};
        String[] all = java.util.Arrays.copyOf(base, base.length + extra.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return all;
    }

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void packetsOnlyOffersEveryRatedRuleAndListsWhatIsPlacedOnTheTableWithNoModelCall() throws Exception {
        assertEquals(0, run(args("--packets-only", "--out-dir", dir.resolve("out").toString())), err());
        assertTrue(out().contains("Rules offered: 2 of 2 (0 need a quoted comment); rule families: 0 pairs (none); tables: 1"), out());
        Path chunk = dir.resolve("out").resolve("r1").resolve("suggestion").resolve("X-1_sugg_chunk01.json");
        JsonNode packet = MAPPER.readTree(chunk.toFile());
        assertEquals("R1", packet.path("ruleIndex").get(0).path("ruleId").asText());
        assertEquals("R2", packet.path("ruleIndex").get(1).path("ruleId").asText());
        assertEquals(2, packet.path("ruleIndex").size());
        assertEquals("[{\"T\":1,\"rules\":[{\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"count\":1}]}]", packet.path("alreadyPlaced").toString());
        assertNull(store.latestJobId("r1", "SUGGESTION"));
    }

    @Test
    void theRarelyUsedRulesAreOfferedOnlyOnRequestAndTheirDropsAreStoredWithTheReason() throws Exception {
        writeCards(card("R1", "HIGH") + card("R2", "NONE"));
        assertEquals(0, run(args("--packets-only", "--out-dir", dir.resolve("o1").toString())), err());
        assertTrue(out().contains("Rules offered: 1 of 2 (0 need a quoted comment)"), out());
        assertEquals(0, run(args("--packets-only", "--offer-gated", "--out-dir", dir.resolve("o2").toString())), err());
        assertTrue(out().contains("Rules offered: 2 of 2 (1 need a quoted comment)"), out());

        ChatClient client = (system, user, schemaName, schema) -> {
            String content = "{\"documentCode\":\"X-1\",\"decisions\":[{\"candId\":\"T1\",\"suggestions\":[{\"ruleId\":\"R2\","
                    + "\"confidence\":\"MEDIUM\",\"evidence\":[\"T1 R1: Question\"],\"rationale\":\"looks like it\"}]}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(args("--offer-gated", "--config", dir.resolve("none").toString()), SuggestCommand.VALUE_OPTIONS, SuggestCommand.FLAG_OPTIONS);
        assertEquals(0, SuggestCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());
        assertTrue(out().contains("left out {NO_COMMENT_EVIDENCE=1}"), out());
        JsonNode decision = store.decisions(store.latestJobId("r1", "SUGGESTION"), "X-1").get(0);
        assertEquals("NONE", decision.path("verdict").asText());
        assertEquals("NO_COMMENT_EVIDENCE", decision.path("suppressed").get(0).path("reason").asText());
        assertEquals(true, decision.path("filters").path("commentGate").asBoolean());
    }

    @Test
    void aFamilyFileMarksThePartnerOfAPlacedRuleAsCoveredAndAWrongIdIsRefused() throws Exception {
        Path families = dir.resolve("families.json");
        Files.writeString(families, "{\"pairs\":[{\"a\":\"R1\",\"b\":\"R2\",\"enabled\":true}]}");
        assertEquals(0, run(args("--packets-only", "--rule-families", families.toString(), "--out-dir", dir.resolve("out").toString())), err());
        assertTrue(out().contains("rule families: 1 pairs"), out());
        JsonNode packet = MAPPER.readTree(dir.resolve("out").resolve("r1").resolve("suggestion").resolve("X-1_sugg_chunk01.json").toFile());
        assertEquals("Sign off", packet.path("alreadyPlaced").get(0).path("rules").get(1).path("coveredBy").asText());
        Files.writeString(families, "{\"pairs\":[{\"a\":\"R1\",\"b\":\"R9\",\"enabled\":true}]}");
        assertEquals(1, run(args("--packets-only", "--rule-families", families.toString())));
        assertTrue(err().contains("R9"), err());
    }

    @Test
    void withNothingToOfferTheCommandEndsQuietlyAndMakesNoJob() throws Exception {
        writeCards(card("R1", "LOW") + card("R2", "LOW"));
        assertEquals(0, run(args("--packets-only")), err());
        assertTrue(out().contains("Rules offered: 0 of 2"), out());
        assertFalse(out().contains("Packets:"));
        assertEquals(0, run(args("--packets-only", "--min-confidence", "LOW", "--out-dir", dir.resolve("o2").toString())), err());
        assertTrue(out().contains("Packets: 1 chunk(s)"), out());
    }

    @Test
    void theModelDecidesEveryTableAndTheJobPointsAtThePlacementJob() throws Exception {
        ChatClient client = (system, user, schemaName, schema) -> {
            assertEquals("suggestion_check", schemaName);
            String content = "{\"documentCode\":\"X-1\",\"decisions\":[{\"candId\":\"T1\",\"suggestions\":[{\"ruleId\":\"R2\","
                    + "\"confidence\":\"MEDIUM\",\"evidence\":[\"T1 R1: Question\"],\"rationale\":\"conditional section\"}]}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(args("--config", dir.resolve("none").toString()), SuggestCommand.VALUE_OPTIONS, SuggestCommand.FLAG_OPTIONS);
        assertEquals(0, SuggestCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());
        JsonNode job = store.job(store.latestJobId("r1", "SUGGESTION"));
        assertEquals("fj-base", job.path("baseJobId").asText());
        assertEquals("sugg-2", job.path("promptVersion").asText());
        assertEquals("DONE", job.path("status").asText());
        assertTrue(out().contains("Coverage: 1 of 1 tables decided, 1 with suggestions {MEDIUM=1}"), out());
        JsonNode decision = store.decisions(store.latestJobId("r1", "SUGGESTION"), "X-1").get(0);
        assertEquals("SUGGEST", decision.path("verdict").asText());
        assertEquals("Show Content", decision.path("suggestions").get(0).path("ruleName").asText());
    }

    @Test
    void aTargetOfAnotherDocumentAndAMissingPlacementJobAreRefused() throws Exception {
        Files.writeString(dir.resolve("Y-1_enriched.json"), ENRICHED.replace("X-1", "Y-1"));
        String[] other = args();
        other[6] = dir.resolve("Y-1_enriched.json").toString();
        assertEquals(1, run(other));
        assertTrue(err().contains("The run is for X-1 but the target file is Y-1"), err());
        assertEquals(1, run(args("--job", "nope")));
        assertTrue(err().contains("Unknown job nope"), err());
        assertEquals(1, run(args("--min-confidence", "BIG")));
        assertTrue(err().contains("--min-confidence must be HIGH, MEDIUM or LOW"), err());
    }
}
