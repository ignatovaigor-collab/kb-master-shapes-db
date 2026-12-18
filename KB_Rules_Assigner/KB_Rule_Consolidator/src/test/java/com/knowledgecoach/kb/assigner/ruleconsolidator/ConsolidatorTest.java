package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsolidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private RunDatabase database;
    private Path dir;

    /** Run r1 (document X-1, parent 5): six pass 1 items and four pass 2 candidates, as the matcher leaves them. */
    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        database = RunDatabase.open(temp.resolve("runs.db"));
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
        }
        job("fj-base", "PLACEMENT", null, "2026-01-01T10:00");
        decision("fj-base", "X-1-001", "R1", "ASSIGN", "HIGH", true, "[]", place(2));
        decision("fj-base", "X-1-002", "R1", "ASSIGN", "MEDIUM", true, "[]", place(3));
        decision("fj-base", "X-1-003", "R1", "REJECT", "HIGH", true, "[]", "[]");
        decision("fj-base", "X-1-004", "R1", "ASSIGN", "HIGH", false, "[\"BAD_PLACEMENT\"]", place(5));
        decision("fj-base", "X-1-005", "R9", "ASSIGN", "HIGH", true, "[]", place(6));
        decision("fj-base", "X-1-006", "R1", "ASSIGN", "HIGH", true, "[]", place(2));
        source("fj-base", "X-1-001", "S1");
        source("fj-base", "X-1-002", "S2");
        source("fj-base", "X-1-004", "S4");
        source("fj-base", "X-1-006", "S6");

        job("fj-ext", "EXTENSION", "fj-base", "2026-01-01T11:00");
        extDecision("fj-ext", "X-1-X001", "ASSIGN", "HIGH", 7, "[]");
        extDecision("fj-ext", "X-1-X002", "ASSIGN", "MEDIUM", 8, "[]");
        extDecision("fj-ext", "X-1-X003", "REJECT", "HIGH", 9, "[]");
        extDecision("fj-ext", "X-1-X004", "ASSIGN", "HIGH", 10, "[]");
        extDecision("fj-ext", "X-1-X005", "ASSIGN", "HIGH", 11, "[\"ASSIGN_WITHOUT_EVIDENCE\"]");
        String packet = "{\"candidates\":[" + candidate("X-1-X001", 7, 2) + "," + candidate("X-1-X002", 8, 2) + ","
                + candidate("X-1-X003", 9, 2) + "," + candidate("X-1-X004", 10, 5) + ","
                + candidate("X-1-X005", 11, 2) + "]}";
        chunk("fj-ext", packet);
    }

    private Consolidator consolidator(RuleNameMapping mapping) {
        return new Consolidator(new DecisionReader(database, MAPPER), MAPPER, mapping, Consolidator.Policy.DEFAULT);
    }

    private static JsonNode item(ObjectNode result, String id) {
        for (JsonNode item : result.path("items")) if (id.equals(item.path("itemId").asText())) return item;
        throw new AssertionError("No item " + id);
    }

    @Test
    void pass1LanesReasonsAndAppliedFollowTheStudioRules() throws Exception {
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("consolidated/1", result.path("schema").asText());
        assertEquals("fj-base", result.path("placementJobId").asText());
        assertEquals("fj-ext", result.path("extensionJobId").asText());
        assertEquals("b1", result.path("buildId").asText());
        assertEquals(5, result.path("parentDocumentId").asInt());

        JsonNode high = item(result, "X-1-001");
        assertEquals("ACCEPT_CANDIDATE", high.path("lane").asText());
        assertTrue(high.path("applied").asBoolean());
        assertEquals("S1", high.path("sourceRuleInstanceId").asText());

        assertEquals("QUICK_CHECK", item(result, "X-1-002").path("lane").asText());
        assertTrue(item(result, "X-1-002").path("applied").asBoolean());

        assertEquals("DECIDE", item(result, "X-1-003").path("lane").asText());
        assertEquals("REJECT", item(result, "X-1-003").path("reason").asText());
        assertFalse(item(result, "X-1-003").path("applied").asBoolean());

        assertEquals("FLAGGED", item(result, "X-1-004").path("lane").asText());
        assertEquals("UNUSABLE", item(result, "X-1-004").path("reason").asText());

        assertEquals("NO_SOURCE_RULE", item(result, "X-1-005").path("reason").asText());

        JsonNode duplicate = item(result, "X-1-006");
        assertEquals("DUPLICATE_PLACEMENT", duplicate.path("reason").asText());
        assertEquals("X-1-001", duplicate.path("duplicateOf").asText());
        assertFalse(duplicate.path("applied").asBoolean());
    }

    @Test
    void theControlsTheAppliedPlacementsNeedAreListedFromThePass1PacketsAndChangeNothingElse() throws Exception {
        ObjectNode without = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        chunk("fj-base", "{\"items\":["
                + "{\"itemId\":\"X-1-001\",\"locationParameters\":[{\"key\":\"g1.p0.r0\",\"role\":\"Target\",\"kbControl\":{\"type\":\"singleSelect\"}}]},"
                + "{\"itemId\":\"X-1-002\",\"locationParameters\":[{\"key\":\"g1.p0.r0\",\"role\":\"Target\",\"kbControl\":{\"type\":\"text\"}}]}]}");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        JsonNode controls = result.path("controls");
        assertEquals(3, controls.size());
        assertEquals(2, controls.get(0).path("R").asInt());
        assertEquals("SELECT", controls.get(0).path("kind").asText());
        assertEquals(3, controls.get(1).path("R").asInt());
        assertEquals("TEXT", controls.get(1).path("kind").asText());
        assertEquals(7, controls.get(2).path("R").asInt());
        assertEquals("SELECT", controls.get(2).path("kind").asText());
        assertEquals(3, result.path("summary").path("controlsRequired").asInt());
        assertEquals(0, result.path("summary").path("controlConflicts").asInt());
        assertEquals(3, result.path("summary").path("applied").asInt());
        assertEquals(without.path("items"), result.path("items"));
        assertEquals(without.path("summary").path("byLane"), result.path("summary").path("byLane"));
    }

    @Test
    void aRunWithoutPass1PacketsHasNoControlEntries() throws Exception {
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals(0, result.path("controls").size());
        assertEquals(0, result.path("summary").path("controlsRequired").asInt());
    }

    @Test
    void extensionIsAppliedOnlyAtTheHighPolicyAndCopiesTheExample() throws Exception {
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        JsonNode accepted = item(result, "X-1-X001");
        assertEquals("ACCEPT_EXTENSION", accepted.path("lane").asText());
        assertTrue(accepted.path("applied").asBoolean());
        assertEquals("X-1-001", accepted.path("exampleItemId").asText());
        assertEquals("S1", accepted.path("sourceRuleInstanceId").asText());
        JsonNode placement = accepted.path("placements").get(0);
        assertEquals("g1.p0.r0", placement.path("key").asText());
        assertEquals(7, placement.path("R").asInt());
        assertEquals(2, placement.path("C").asInt());

        assertEquals("REVIEW_EXTENSION", item(result, "X-1-X002").path("lane").asText());
        assertEquals("BELOW_POLICY", item(result, "X-1-X002").path("reason").asText());
        assertFalse(item(result, "X-1-X002").path("applied").asBoolean());

        assertEquals("EXTENSION_NOT_APPLIED", item(result, "X-1-X003").path("lane").asText());
        assertEquals("NO_EXAMPLE_SOURCE", item(result, "X-1-X004").path("reason").asText());
        assertEquals("BELOW_POLICY", item(result, "X-1-X005").path("reason").asText());

        JsonNode summary = result.path("summary");
        assertEquals(3, summary.path("applied").asInt());
        assertEquals(2, summary.path("appliedByPass").path("PLACEMENT").asInt());
        assertEquals(1, summary.path("appliedByPass").path("EXTENSION").asInt());
    }

    @Test
    void aLowerPolicyAppliesMediumExtensions() throws Exception {
        ObjectNode result = new Consolidator(new DecisionReader(database, MAPPER), MAPPER, RuleNameMapping.EMPTY,
                new Consolidator.Policy("MEDIUM")).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-X002").path("applied").asBoolean());
        assertFalse(item(result, "X-1-X001").path("applied").asBoolean());
    }

    @Test
    void ruleMappingSkipsAndFlagsByRuleId() throws Exception {
        Path file = dir.resolve("mapping.json");
        Files.writeString(file, "{\"rules\":{\"R9\":{\"action\":\"SKIP\",\"note\":\"renamed\"},\"R1\":{\"action\":\"FLAG\",\"note\":\"check\"}}}");
        ObjectNode result = consolidator(RuleNameMapping.load(file, MAPPER)).consolidate("r1", null, null);

        assertEquals("FLAGGED", item(result, "X-1-001").path("lane").asText());
        assertTrue(item(result, "X-1-001").path("applied").asBoolean());
        assertTrue(item(result, "X-1-001").path("flags").toString().contains("RULE_MAPPING_FLAG"));
        assertEquals("NO_SOURCE_RULE", item(result, "X-1-005").path("reason").asText());
    }

    @Test
    void skippedRuleIsNotApplied() throws Exception {
        Path file = dir.resolve("mapping.json");
        Files.writeString(file, "{\"rules\":{\"R1\":{\"action\":\"SKIP\"}}}");
        ObjectNode result = consolidator(RuleNameMapping.load(file, MAPPER)).consolidate("r1", null, null);

        assertEquals("MAPPING_SKIP", item(result, "X-1-001").path("reason").asText());
        assertFalse(item(result, "X-1-001").path("applied").asBoolean());
        assertEquals("MAPPING_SKIP", item(result, "X-1-X001").path("reason").asText());
    }

    @Test
    void badMappingActionIsRefused() throws Exception {
        Path file = dir.resolve("mapping.json");
        Files.writeString(file, "{\"rules\":{\"R1\":{\"action\":\"DROP\"}}}");
        assertThrows(IllegalArgumentException.class, () -> RuleNameMapping.load(file, MAPPER));
    }

    @Test
    void withoutAnExtensionJobOnlyPass1Counts() throws Exception {
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM judgement_job WHERE job_id='fj-ext'");
        }
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(result.path("extensionJobId").isNull());
        assertEquals(6, result.path("items").size());
    }

    @Test
    void theExampleWithTheSameCellsWinsOverOtherItemsOnItsRow() throws Exception {
        decision("fj-base", "X-1-007", "R1", "ASSIGN", "HIGH", true, "[]", "[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":4,\"C\":3}]");
        decision("fj-base", "X-1-008", "R1", "ASSIGN", "HIGH", true, "[]", "[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":4,\"C\":2}]");
        source("fj-base", "X-1-007", "S7");
        source("fj-base", "X-1-008", "S8");
        job("fj-ext2", "EXTENSION", "fj-base", "2026-01-01T12:00");
        extDecision("fj-ext2", "X-1-Y001", "ASSIGN", "HIGH", 12, "[]");
        chunk("fj-ext2", "{\"candidates\":[" + candidate("X-1-Y001", 12, 4) + "]}");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("fj-ext2", result.path("extensionJobId").asText());
        assertEquals("X-1-008", item(result, "X-1-Y001").path("exampleItemId").asText());
        assertEquals("S8", item(result, "X-1-Y001").path("sourceRuleInstanceId").asText());
    }

    @Test
    void aJobThatFinishedWithErrorsIsNotUsedAndAnUnfinishedDocumentIsRefused() throws Exception {
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE judgement_job SET status='COMPLETED_WITH_ERRORS' WHERE job_id='fj-base'");
        }
        assertThrows(IllegalArgumentException.class, () -> consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null));

        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE judgement_document SET status='FAILED' WHERE job_id='fj-base'");
        }
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> consolidator(RuleNameMapping.EMPTY).consolidate("r1", "fj-base", null));
        assertTrue(e.getMessage().contains("did not finish"));
    }

    @Test
    void engineAgreementIsOnlyASignalAndNeverChangesLanesOrWhatIsApplied() throws Exception {
        ObjectNode plain = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        assertFalse(item(plain, "X-1-001").has("agreement"), "without the engine there is no agreement");
        assertFalse(plain.path("summary").has("byAgreement"));

        java.util.Map<String, JsonNode> engine = new java.util.HashMap<>();
        engine.put("X-1-001", MAPPER.readTree("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":2,\"C\":2}]"));
        engine.put("X-1-002", MAPPER.readTree("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":9,\"C\":2}]"));
        engine.put("X-1-003", MAPPER.readTree("[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":4,\"C\":2}]"));
        ObjectNode withEngine = consolidator(RuleNameMapping.EMPTY).withEngine(engine).consolidate("r1", null, null);

        assertEquals("AGREE", item(withEngine, "X-1-001").path("agreement").asText());
        assertEquals("DISAGREE", item(withEngine, "X-1-002").path("agreement").asText());
        assertEquals("ENGINE_ONLY", item(withEngine, "X-1-003").path("agreement").asText(), "the model refused, the engine did not");
        assertEquals("LLM_ONLY", item(withEngine, "X-1-005").path("agreement").asText());
        assertEquals(9, item(withEngine, "X-1-002").path("engine").get(0).path("R").asInt(), "the engine's cell is kept for the review");
        assertFalse(item(withEngine, "X-1-X001").has("agreement"), "an extension has no engine answer");
        assertEquals(1, withEngine.path("summary").path("byAgreement").path("DISAGREE").asInt());

        assertEquals(plain.path("summary").path("byLane"), withEngine.path("summary").path("byLane"));
        assertEquals(plain.path("summary").path("applied"), withEngine.path("summary").path("applied"));
        for (JsonNode before : plain.path("items")) {
            JsonNode after = item(withEngine, before.path("itemId").asText());
            assertEquals(before.path("lane"), after.path("lane"), before.path("itemId").asText());
            assertEquals(before.path("applied"), after.path("applied"), before.path("itemId").asText());
        }
    }

    @Test
    void unknownRunIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> consolidator(RuleNameMapping.EMPTY).consolidate("nope", null, null));
    }

    private static String suggestionDecision(int table, String... suggestions) {
        return "{\"itemId\":\"T" + table + "\",\"T\":" + table + ",\"verdict\":\"" + (suggestions.length == 0 ? "NONE" : "SUGGEST")
                + "\",\"confidence\":\"MEDIUM\",\"suggestions\":[" + String.join(",", suggestions) + "]}";
    }

    private static String suggestion(String rule, String confidence) {
        return "{\"ruleId\":\"" + rule + "\",\"ruleName\":\"Rule " + rule + "\",\"confidence\":\"" + confidence
                + "\",\"evidence\":[\"T1 R2\"],\"rationale\":\"why\"}";
    }

    @Test
    void suggestionsAreListedApartStrongestFirstAndNeverChangeItemsOrWhatIsApplied() throws Exception {
        ObjectNode plain = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        assertTrue(plain.path("suggestionJobId").isNull());
        assertEquals(0, plain.path("suggestions").size());
        assertEquals(0, plain.path("summary").path("suggestions").asInt());

        job("fj-sug", "SUGGESTION", "fj-base", "2026-01-01T12:00");
        insertDecision("fj-sug", "T1", "", "SUGGEST", "MEDIUM", true, "[\"SUGGESTION_WITHOUT_EVIDENCE\"]",
                suggestionDecision(1, suggestion("R7", "LOW"), suggestion("R8", "MEDIUM")));
        insertDecision("fj-sug", "T2", "", "SUGGEST", "HIGH", true, "[]", suggestionDecision(2, suggestion("R7", "HIGH")));
        insertDecision("fj-sug", "T3", "", "NONE", "NONE", true, "[]", suggestionDecision(3));
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("fj-sug", result.path("suggestionJobId").asText());
        assertEquals(3, result.path("summary").path("suggestions").asInt());
        JsonNode first = result.path("suggestions").get(0);
        assertEquals("R7", first.path("ruleId").asText());
        assertEquals(2, first.path("table").asInt());
        assertEquals("HIGH", first.path("confidence").asText());
        assertEquals("MEDIUM", result.path("suggestions").get(1).path("confidence").asText());
        assertEquals("LOW", result.path("suggestions").get(2).path("confidence").asText());
        assertEquals("[\"SUGGESTION_WITHOUT_EVIDENCE\"]", result.path("suggestions").get(1).path("flags").toString());
        assertEquals(plain.path("items"), result.path("items"));
        assertEquals(plain.path("summary").path("applied"), result.path("summary").path("applied"));
        assertEquals(plain.path("summary").path("byLane"), result.path("summary").path("byLane"));
    }

    @Test
    void suggestionsLeftOutByPass3AreListedWithTheirReasonAndTheFiltersThatWereUsed() throws Exception {
        ObjectNode plain = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        assertEquals(0, plain.path("suggestionsLeftOut").size());
        assertEquals(0, plain.path("suggestionFilters").size(), "a run without pass 3 names no filters");

        job("fj-sug", "SUGGESTION", "fj-base", "2026-01-01T12:00");
        String left = "[{\"ruleId\":\"R9\",\"ruleName\":\"Rule R9\",\"reason\":\"FAMILY_COVERED\",\"coveredBy\":\"Rule R7\","
                + "\"confidence\":\"HIGH\",\"evidence\":[\"T2 R1\"],\"rationale\":\"why\"},"
                + "{\"ruleId\":\"R8\",\"ruleName\":\"Rule R8\",\"reason\":\"NO_COMMENT_EVIDENCE\",\"confidence\":\"MEDIUM\","
                + "\"evidence\":[\"T1 R2\"],\"rationale\":\"why\"}]";
        insertDecision("fj-sug", "T2", "", "SUGGEST", "HIGH", true, "[]",
                "{\"itemId\":\"T2\",\"T\":2,\"verdict\":\"SUGGEST\",\"confidence\":\"HIGH\",\"suggestions\":[" + suggestion("R7", "HIGH")
                        + "],\"suppressed\":" + left + ",\"filters\":{\"families\":\"abc\",\"familyPairs\":2,\"commentGate\":true}}");
        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals(1, result.path("suggestions").size());
        assertEquals(2, result.path("suggestionsLeftOut").size());
        assertEquals("R8", result.path("suggestionsLeftOut").get(0).path("ruleId").asText(), "sorted by table, then rule name");
        assertEquals("Rule R7", result.path("suggestionsLeftOut").get(1).path("coveredBy").asText());
        assertEquals(1, result.path("summary").path("suggestionsLeftOut").path("FAMILY_COVERED").asInt());
        assertEquals(1, result.path("summary").path("suggestionsLeftOut").path("NO_COMMENT_EVIDENCE").asInt());
        assertEquals("abc", result.path("suggestionFilters").path("families").asText());
        assertEquals(1, result.path("summary").path("suggestions").asInt(), "left-out suggestions are not counted as suggestions");
    }

    @Test
    void aSuggestionForARuleTheMappingSkipsIsLeftOutAndAFlaggedOneSaysSo() throws Exception {
        job("fj-sug", "SUGGESTION", "fj-base", "2026-01-01T12:00");
        insertDecision("fj-sug", "T1", "", "SUGGEST", "MEDIUM", true, "[]",
                suggestionDecision(1, suggestion("R7", "HIGH"), suggestion("R8", "HIGH")));
        Path file = dir.resolve("mapping.json");
        Files.writeString(file, "{\"rules\":{\"R7\":{\"action\":\"SKIP\"},\"R8\":{\"action\":\"FLAG\"}}}");
        ObjectNode result = consolidator(RuleNameMapping.load(file, MAPPER)).consolidate("r1", null, null);

        assertEquals(1, result.path("suggestions").size());
        assertEquals("R8", result.path("suggestions").get(0).path("ruleId").asText());
        assertTrue(result.path("suggestions").get(0).path("flags").toString().contains("RULE_MAPPING_FLAG"));
    }

    @Test
    void aSuggestionJobOfAnotherPlacementJobIsNotUsedUnlessNamed() throws Exception {
        job("fj-other", "PLACEMENT", null, "2025-12-31T10:00");
        job("fj-sug", "SUGGESTION", "fj-other", "2026-01-01T12:00");
        insertDecision("fj-sug", "T1", "", "SUGGEST", "MEDIUM", true, "[]", suggestionDecision(1, suggestion("R7", "HIGH")));

        assertTrue(consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null).path("suggestionJobId").isNull());
        assertEquals(1, consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null, "fj-sug").path("suggestions").size());
    }

    // ---- fixture helpers (the matcher's tables, written directly so this module needs no matcher classes)

    private void markupJob() throws Exception {
        job("fj-mk", "MARKUP", "fj-base", "2026-01-01T13:00");
        markup("X-1-T01-W1.c2.2", "CONTROL", "HIGH", true, "[]", "\"T\":1,\"R\":2,\"C\":2,\"kind\":\"SIGNOFF\",\"cloneFrom\":null");
        markup("X-1-T01-W1.c3.2", "CONTROL", "MEDIUM", true, "[]", "\"T\":1,\"R\":3,\"C\":2,\"kind\":\"TEXT\",\"cloneFrom\":null");
        markup("X-1-T01-W1.c4.2", "CONTROL", "HIGH", false, "[\"CELL_HAS_TEXT\"]", "\"T\":1,\"R\":4,\"C\":2,\"kind\":\"TEXT\",\"cloneFrom\":null");
        markup("X-1-T01-W1.h3", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":3,\"parentR\":2,\"level\":1");
        markup("X-1-T01-W1.h4", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":4,\"parentR\":3,\"level\":2");
        markup("X-1-T01-W1.h5", "HIERARCHY", "MEDIUM", true, "[]", "\"T\":1,\"R\":5,\"parentR\":4,\"level\":3");
        markup("X-1-T01-W1.h6", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":6,\"parentR\":5,\"level\":4");
        markup("X-1-T01-W1.h8", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":8,\"parentR\":7,\"level\":2");
    }

    private void markup(String id, String verdict, String confidence, boolean usable, String flags, String fields) throws Exception {
        insertDecision("fj-mk", id, "", verdict, confidence, usable, flags,
                "{\"itemId\":\"" + id + "\",\"verdict\":\"" + verdict + "\",\"confidence\":\"" + confidence + "\"," + fields + ",\"evidence\":[\"KB\"]}");
    }

    private static JsonNode entry(JsonNode list, int row, int cell) {
        for (JsonNode e : list) if (e.path("R").asInt() == row && (cell == 0 || e.path("C").asInt() == cell)) return e;
        throw new AssertionError("No entry at row " + row);
    }

    @Test
    void aMarkupJobAddsAMarkupSectionAppliedAtTheHighPolicyAndChangesNothingElse() throws Exception {
        ObjectNode plain = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        assertFalse(plain.has("markup"), "a run without a markup job has no markup section");
        markupJob();

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        JsonNode markup = result.path("markup");
        assertEquals("fj-mk", markup.path("jobId").asText());
        assertEquals("HIGH", markup.path("policy").path("controlsConfidence").asText());
        assertTrue(entry(markup.path("controls"), 2, 2).path("applied").asBoolean());
        assertEquals("SIGNOFF", entry(markup.path("controls"), 2, 2).path("kind").asText());
        assertEquals("BELOW_POLICY", entry(markup.path("controls"), 3, 2).path("reason").asText());
        assertEquals("FLAGGED", entry(markup.path("controls"), 4, 2).path("reason").asText());
        assertEquals("[\"CELL_HAS_TEXT\"]", entry(markup.path("controls"), 4, 2).path("flags").toString());
        assertTrue(entry(markup.path("hierarchy"), 3, 0).path("applied").asBoolean());
        assertTrue(entry(markup.path("hierarchy"), 4, 0).path("applied").asBoolean());
        assertEquals("BELOW_POLICY", entry(markup.path("hierarchy"), 5, 0).path("reason").asText());
        assertEquals("PARENT_NOT_APPLIED", entry(markup.path("hierarchy"), 6, 0).path("reason").asText());
        assertEquals("LEVEL_INCONSISTENT", entry(markup.path("hierarchy"), 8, 0).path("reason").asText(), "a parent with no entry is top-level");
        JsonNode summary = result.path("summary");
        assertEquals(1, summary.path("markupControlsApplied").asInt());
        assertEquals(2, summary.path("markupControlsForReview").asInt());
        assertEquals(2, summary.path("markupRowsApplied").asInt());
        assertEquals(3, summary.path("markupRowsForReview").asInt());
        assertEquals(1, summary.path("markupNotApplied").path("PARENT_NOT_APPLIED").asInt());
        assertEquals(plain.path("items"), result.path("items"));
        assertEquals(plain.path("summary").path("byLane"), result.path("summary").path("byLane"));
    }

    @Test
    void theMediumPolicyAppliesMediumControlsButNeverMediumRows() throws Exception {
        markupJob();

        ObjectNode result = new Consolidator(new DecisionReader(database, MAPPER), MAPPER, RuleNameMapping.EMPTY,
                new Consolidator.Policy("HIGH", "MEDIUM")).consolidate("r1", null, null);

        JsonNode markup = result.path("markup");
        assertEquals("MEDIUM", markup.path("policy").path("controlsConfidence").asText());
        assertTrue(entry(markup.path("controls"), 3, 2).path("applied").asBoolean());
        assertEquals("FLAGGED", entry(markup.path("controls"), 4, 2).path("reason").asText(), "a flagged entry is never applied");
        assertEquals("BELOW_POLICY", entry(markup.path("hierarchy"), 5, 0).path("reason").asText());
        assertEquals("MEDIUM", result.path("policy").path("markupControlsConfidence").asText());
        assertThrows(IllegalArgumentException.class, () -> new Consolidator.Policy("HIGH", "LOW"));
    }

    @Test
    void aChildRowNeedsTheLevelOfItsAppliedParentPlusOneAndTheParentMayComeFromAnotherWindow() throws Exception {
        job("fj-mk", "MARKUP", "fj-base", "2026-01-01T13:00");
        markup("X-1-T01-W1.h3", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":3,\"parentR\":2,\"level\":1");
        markup("X-1-T01-W1.h4", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":4,\"parentR\":3,\"level\":3");
        markup("X-1-T01-W2.h5", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":5,\"parentR\":3,\"level\":2");
        markup("X-1-T01-W2.h5b", "HIERARCHY", "HIGH", true, "[]", "\"T\":1,\"R\":5,\"parentR\":3,\"level\":2");
        markup("X-1-T01-W2.c6", "CONTROL", "HIGH", true, "[]", "\"T\":1,\"R\":6,\"C\":2,\"kind\":\"TEXT\",\"cloneFrom\":null");
        markup("X-1-T01-W2.c6b", "CONTROL", "HIGH", true, "[]", "\"T\":1,\"R\":6,\"C\":2,\"kind\":\"TEXT\",\"cloneFrom\":null");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        JsonNode summary = result.path("summary");
        assertEquals("LEVEL_INCONSISTENT", entry(result.path("markup").path("hierarchy"), 4, 0).path("reason").asText(), "level 3 under a level 1 parent");
        assertEquals(2, summary.path("markupRowsApplied").asInt(), "row 3, and one of the two entries for row 5 (its parent is in an earlier window)");
        assertEquals(1, summary.path("markupNotApplied").path("LEVEL_INCONSISTENT").asInt());
        assertEquals(2, summary.path("markupNotApplied").path("DUPLICATE").asInt(), "one duplicate row entry and one duplicate control entry");
        assertEquals(1, summary.path("markupControlsApplied").asInt());
    }

    @Test
    void theReferencesIntoOtherFormsAreCopiedFromTheRunWithTheirStatusAndCountedByStatus() throws Exception {
        ObjectNode none = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);
        assertEquals(0, none.path("foreignReferences").size());
        assertEquals(0, none.path("summary").path("foreignReferences").asInt());

        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_foreign_reference(inheritance_run_id,kb_landlord_uri,kb_object_id,kb_document_id,kb_form_code,"
                    + "object_type,kb_table,kb_row,kb_cell,roles,sibling_code,sibling_object_id,sibling_table,sibling_row,sibling_cell,score,"
                    + "status,detail,resolved_at) VALUES ('r1','http://x/taakc/f','o1',95,'CMP-100','table_cell',1,2,3,'Answer,cell','CMP-100','s-1',"
                    + "1,2,3,1.0,'RESOLVED',NULL,'2026-01-01')");
            s.executeUpdate("INSERT INTO run_foreign_reference(inheritance_run_id,kb_landlord_uri,kb_object_id,kb_document_id,kb_form_code,"
                    + "object_type,roles,status,detail,resolved_at) VALUES ('r1','http://x/taakc/f','o2',95,'CMP-100','table_cell','Value Source',"
                    + "'NO_SIBLING','No document of the title has CMP-100 as its parent','2026-01-01')");
        }

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        JsonNode refs = result.path("foreignReferences");
        assertEquals(2, refs.size());
        JsonNode resolved = refs.get(0);
        assertEquals("RESOLVED", resolved.path("status").asText());
        assertEquals("o1", resolved.path("kbObjectId").asText());
        assertEquals("[\"Answer\",\"cell\"]", resolved.path("roles").toString());
        assertEquals("{\"T\":1,\"R\":2,\"C\":3}", resolved.path("kbAt").toString());
        assertEquals("CMP-100", resolved.path("siblingCode").asText());
        assertEquals("s-1", resolved.path("siblingObjectId").asText());
        assertEquals("{\"T\":1,\"R\":2,\"C\":3}", resolved.path("siblingAt").toString());
        assertEquals(1.0, resolved.path("score").asDouble());
        JsonNode open = refs.get(1);
        assertEquals("NO_SIBLING", open.path("status").asText());
        assertTrue(open.path("siblingCode").isNull() && open.path("score").isNull() && open.path("siblingAt").path("T").isNull());
        assertEquals(2, result.path("summary").path("foreignReferences").asInt());
        assertEquals(1, result.path("summary").path("foreignReferencesByStatus").path("RESOLVED").asInt());
        assertEquals(1, result.path("summary").path("foreignReferencesByStatus").path("NO_SIBLING").asInt());
    }

    @Test
    void aMarkupJobOfAnotherPlacementJobIsNotUsed() throws Exception {
        job("fj-other", "PLACEMENT", null, "2025-12-31T10:00");
        job("fj-mk", "MARKUP", "fj-other", "2026-01-01T13:00");

        assertFalse(consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null).has("markup"));
    }

    // ---- fixture helpers (the matcher's tables, written directly so this module needs no matcher classes)

    @Test
    void ofTwoItemsOnTheSameCellsTheHigherConfidenceStaysAppliedEvenWhenItComesLater() throws Exception {
        decision("fj-base", "X-1-007", "R1", "ASSIGN", "HIGH", true, "[]", place(3));
        source("fj-base", "X-1-007", "S7");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("DUPLICATE_PLACEMENT", item(result, "X-1-002").path("reason").asText());
        assertEquals("X-1-007", item(result, "X-1-002").path("duplicateOf").asText());
        assertFalse(item(result, "X-1-002").path("applied").asBoolean());
        assertTrue(item(result, "X-1-007").path("applied").asBoolean());
    }

    @Test
    void ofThreeRepeatsTheBestStaysAndALowOneThatLosesIsNotFlaggedAsApplied() throws Exception {
        decision("fj-base", "X-1-007", "R1", "ASSIGN", "LOW", true, "[]", place(9));
        decision("fj-base", "X-1-008", "R1", "ASSIGN", "MEDIUM", true, "[]", place(9));
        decision("fj-base", "X-1-009", "R1", "ASSIGN", "HIGH", true, "[]", place(9));
        source("fj-base", "X-1-007", "S7");
        source("fj-base", "X-1-008", "S8");
        source("fj-base", "X-1-009", "S9");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-009").path("applied").asBoolean());
        for (String loser : new String[] {"X-1-007", "X-1-008"}) {
            assertFalse(item(result, loser).path("applied").asBoolean());
            assertEquals("X-1-009", item(result, loser).path("duplicateOf").asText());
        }
        assertEquals(0, item(result, "X-1-007").path("flags").size());
        assertEquals(0, result.path("summary").path("lowConfidenceApplied").asInt());
    }

    @Test
    void anAppliedLowConfidencePlacementIsFlaggedAndCounted() throws Exception {
        decision("fj-base", "X-1-007", "R1", "ASSIGN", "LOW", true, "[]", place(8));
        source("fj-base", "X-1-007", "S7");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-007").path("applied").asBoolean());
        assertEquals("LOW_CONFIDENCE", item(result, "X-1-007").path("flags").get(0).asText());
        assertEquals(0, item(result, "X-1-001").path("flags").size());
        assertEquals(1, result.path("summary").path("lowConfidenceApplied").asInt());
    }

    @Test
    void instancesThatDifferInTheirInputValuesAreNotDuplicates() throws Exception {
        proposal("S1", "adverse");
        proposal("S6", "disclaimer");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-001").path("applied").asBoolean());
        assertTrue(item(result, "X-1-006").path("applied").asBoolean());
        assertTrue(item(result, "X-1-006").path("reason").isNull());
    }

    @Test
    void instancesWithTheSameInputValuesAreStillDuplicates() throws Exception {
        proposal("S1", "adverse");
        proposal("S6", "adverse");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("DUPLICATE_PLACEMENT", item(result, "X-1-006").path("reason").asText());
    }

    @Test
    void instancesThatPointAtDifferentObjectsOfAnotherFormAreNotDuplicates() throws Exception {
        externalProposal("S1", "obj-a");
        externalProposal("S6", "obj-b");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-001").path("applied").asBoolean());
        assertTrue(item(result, "X-1-006").path("applied").asBoolean());
    }

    @Test
    void instancesThatPointAtTheSameObjectOfAnotherFormAreStillDuplicates() throws Exception {
        externalProposal("S1", "obj-a");
        externalProposal("S6", "obj-a");

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertEquals("DUPLICATE_PLACEMENT", item(result, "X-1-006").path("reason").asText());
    }

    @Test
    void aReferenceWithNoValueTextIsToldApartByItsTargetObjectToo() throws Exception {
        externalProposal("S1", "obj-a", true);
        externalProposal("S6", "obj-b", true);

        ObjectNode result = consolidator(RuleNameMapping.EMPTY).consolidate("r1", null, null);

        assertTrue(item(result, "X-1-006").path("applied").asBoolean());
    }

    private void externalProposal(String source, String objectId) throws Exception {
        externalProposal(source, objectId, false);
    }

    private void externalProposal(String source, String objectId, boolean blankValue) throws Exception {
        String value = blankValue ? "null" : "\"{\\\"objectType\\\":\\\"tableCell\\\",\\\"objectId\\\":\\\"" + objectId + "\\\"}\"";
        String raw = "{\"parameterMappings\":[{\"groupPosition\":1,\"parameterPosition\":2,\"repetitionIndex\":0,"
                + "\"method\":\"PRESERVE_EXTERNAL_REFERENCE\",\"targetObjectId\":\"" + objectId + "\",\"targetValueJson\":" + value + "}]}";
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO run_rule_proposal(inheritance_run_id,reference_build_id,run_document_id,rule_id,placement_method,decision,"
                        + "source_rule_instance_id,provenance_json,raw_proposal_json) VALUES('r1','b1',1,'R1','DIRECT_LINEAGE','AUTO',?,'{}',?)")) {
            p.setString(1, source);
            p.setString(2, raw);
            p.executeUpdate();
        }
    }

    private void proposal(String source, String answer) throws Exception {
        String raw = "{\"parameterMappings\":[{\"groupPosition\":0,\"parameterPosition\":1,\"repetitionIndex\":0,"
                + "\"targetValueJson\":\"{\\\"objectId\\\":\\\"c\\\",\\\"inputValue\\\":\\\"" + answer + "\\\"}\"}]}";
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO run_rule_proposal(inheritance_run_id,reference_build_id,run_document_id,rule_id,placement_method,decision,"
                        + "source_rule_instance_id,provenance_json,raw_proposal_json) VALUES('r1','b1',1,'R1','DIRECT_LINEAGE','AUTO',?,'{}',?)")) {
            p.setString(1, source);
            p.setString(2, raw);
            p.executeUpdate();
        }
    }

    private static String place(int row) {
        return "[{\"key\":\"g1.p0.r0\",\"T\":1,\"R\":" + row + ",\"C\":2}]";
    }

    /** Like the packet: the examples name the target row they were taken from, not the pass 1 item. */
    private static String candidate(String id, int row, int exampleRow) {
        return "{\"candId\":\"" + id + "\",\"ruleId\":\"R1\",\"T\":1,\"R\":" + row + ",\"cells\":[{\"role\":\"Target\",\"C\":2}],"
                + "\"examples\":[{\"kbRowLabel\":\"a\",\"R\":" + exampleRow + ",\"targetRowText\":[\"a\"]}]}";
    }

    private void job(String id, String kind, String base, String created) throws Exception {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO judgement_job(job_id,package_name,status,prompt_version,prompt_hash,model,effort,created_at,pass_kind,base_job_id)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            p.setString(1, id);
            p.setString(2, "pkg");
            p.setString(3, "DONE");
            p.setString(4, "v");
            p.setString(5, "h");
            p.setString(6, "m");
            p.setString(7, "e");
            p.setString(8, created);
            p.setString(9, kind);
            p.setString(10, base);
            p.executeUpdate();
            try (PreparedStatement d = c.prepareStatement(
                    "INSERT INTO judgement_document(job_id,document_code,attempt,run_id,parent_document_id,source_mode,status) VALUES(?,?,?,?,?,?,?)")) {
                d.setString(1, id);
                d.setString(2, "X-1");
                d.setInt(3, 1);
                d.setString(4, "r1");
                d.setLong(5, 5);
                d.setString(6, "CONFIRMED");
                d.setString(7, "DONE");
                d.executeUpdate();
            }
        }
    }

    private void decision(String job, String item, String rule, String verdict, String confidence, boolean usable, String flags,
            String placements) throws Exception {
        String json = "{\"itemId\":\"" + item + "\",\"ruleId\":\"" + rule + "\",\"ruleName\":\"Rule " + rule + "\",\"verdict\":\"" + verdict
                + "\",\"confidence\":\"" + confidence + "\",\"rationale\":\"why\",\"placements\":" + placements + "}";
        insertDecision(job, item, rule, verdict, confidence, usable, flags, json);
    }

    private void extDecision(String job, String cand, String verdict, String confidence, int row, String flags) throws Exception {
        String json = "{\"itemId\":\"" + cand + "\",\"candId\":\"" + cand + "\",\"ruleId\":\"R1\",\"ruleName\":\"Rule R1\",\"T\":1,\"R\":" + row
                + ",\"cells\":[{\"role\":\"Target\",\"C\":2}],\"verdict\":\"" + verdict + "\",\"confidence\":\"" + confidence
                + "\",\"rationale\":\"why\",\"evidence\":[]}";
        insertDecision(job, cand, "R1", verdict, confidence, true, flags, json);
    }

    private void insertDecision(String job, String item, String rule, String verdict, String confidence, boolean usable, String flags,
            String json) throws Exception {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO judgement_decision(job_id,document_code,attempt,chunk_name,item_id,rule_id,rule_name,verdict,confidence,usable,flags_json,decision_json)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
            p.setString(1, job);
            p.setString(2, "X-1");
            p.setInt(3, 1);
            p.setString(4, "chunk01");
            p.setString(5, item);
            p.setString(6, rule);
            p.setString(7, "Rule " + rule);
            p.setString(8, verdict);
            p.setString(9, confidence);
            p.setInt(10, usable ? 1 : 0);
            p.setString(11, flags);
            p.setString(12, json);
            p.executeUpdate();
        }
    }

    private void source(String job, String item, String source) throws Exception {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO judgement_item_source(job_id,document_code,attempt,item_id,source_rule_instance_id) VALUES(?,?,?,?,?)")) {
            p.setString(1, job);
            p.setString(2, "X-1");
            p.setInt(3, 1);
            p.setString(4, item);
            p.setString(5, source);
            p.executeUpdate();
        }
    }

    private void chunk(String job, String packet) throws Exception {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO judgement_chunk(job_id,document_code,attempt,chunk_name,status,packet_json) VALUES(?,?,?,?,?,?)")) {
            p.setString(1, job);
            p.setString(2, "X-1");
            p.setInt(3, 1);
            p.setString(4, "chunk01");
            p.setString(5, "DONE");
            p.setString(6, packet);
            p.executeUpdate();
        }
    }
}
