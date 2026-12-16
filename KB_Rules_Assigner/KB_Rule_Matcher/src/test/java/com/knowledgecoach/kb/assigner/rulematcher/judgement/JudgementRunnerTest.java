package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JudgementRunnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private RunDatabase database;
    private JudgementStore store;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        database = RunDatabase.open(dir.resolve("runs.db"));
        store = new JudgementStore(database, MAPPER);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
        }
    }

    private static RunView runView(int items) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode placements = root.putArray("placements");
        for (int i = 1; i <= items; i++) placements.addObject().put("sourceRuleInstanceId", "RI-" + i);
        return new RunView("r1", "X-1", "b1", 5L, "CONFIRMED", root);
    }

    private static ObjectNode packet(int firstItem, int count) {
        ObjectNode packet = MAPPER.createObjectNode();
        packet.putObject("document").put("code", "X-1");
        packet.putArray("targetTables").addObject().put("T", 1).putArray("rows").addArray().add("a");
        ArrayNode items = packet.putArray("items");
        for (int i = firstItem; i < firstItem + count; i++) {
            ObjectNode item = items.addObject();
            item.put("itemId", "X-1-" + String.format("%03d", i));
            item.put("ruleId", "R" + i);
            item.put("ruleName", "Rule " + i);
            item.putArray("locationParameters").addObject().put("key", "g1.p1.r0");
        }
        return packet;
    }

    private static PacketSource source(ObjectNode... packets) {
        return (code, run) -> {
            List<PacketSource.Chunk> chunks = new ArrayList<>();
            for (int i = 0; i < packets.length; i++) chunks.add(new PacketSource.Chunk("X-1_kz_chunk0" + (i + 1), packets[i]));
            return chunks;
        };
    }

    /** A valid answer to whatever packet is in the user message. */
    private static ChatClient.Completion valid(String userMessage) throws IOException {
        JsonNode packet = MAPPER.readTree(userMessage.substring(userMessage.indexOf("PACKET:\n") + "PACKET:\n".length()));
        ArrayNode decisions = MAPPER.createArrayNode();
        for (JsonNode item : packet.path("items")) {
            ObjectNode d = decisions.addObject();
            d.put("itemId", item.path("itemId").asText());
            d.put("verdict", "ASSIGN");
            d.put("confidence", "HIGH");
            d.putArray("placements").addObject().put("key", "g1.p1.r0").put("T", 1).put("R", 1).put("C", 1);
        }
        ObjectNode response = MAPPER.createObjectNode();
        response.set("decisions", decisions);
        return new ChatClient.Completion(200, response.toString(), "stop", 100, 20, 5, 7, "req-1", "{\"raw\":true}", null);
    }

    private JudgementRunner runner(Function<String, ChatClient.Completion> behavior) {
        ChatClient client = (system, user, schemaName, schema) -> {
            calls.incrementAndGet();
            return behavior.apply(user);
        };
        LlmSettings settings = new LlmSettings("https://x.example/y", "k", "test-model", "low", 100, 10, 2);
        PromptCatalog prompts = new PromptCatalog("t-1", "final_judgement", "system", MAPPER.createObjectNode());
        return new JudgementRunner(store, settings, client, prompts, PassSpec.PLACEMENT, new JudgementValidator(MAPPER), 0);
    }

    private static ChatClient.Completion validOrThrow(String user) {
        try {
            return valid(user);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private long count(String sql) throws Exception {
        try (Connection c = database.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    private String text(String sql) throws Exception {
        try (Connection c = database.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getString(1);
        }
    }

    @Test
    void theJobRequestIsKeptWithoutTheKeyOrTheEndpoint() throws Exception {
        runner(JudgementRunnerTest::validOrThrow).run("p", runView(1), source(packet(1, 1)));
        assertEquals("system", text("SELECT system_prompt FROM judgement_job_request"));
        assertEquals("final_judgement", text("SELECT schema_name FROM judgement_job_request"));
        String params = text("SELECT params_json FROM judgement_job_request");
        assertTrue(params.contains("test-model") && params.contains("low"));
        assertTrue(!params.contains("x.example") && !params.contains("\"k\""));
    }

    @Test
    void everyTryIsLoggedWithItsOutcomeAndItsRawAnswer() throws Exception {
        AtomicInteger n = new AtomicInteger();
        runner(user -> n.incrementAndGet() == 1
                ? new ChatClient.Completion(200, "not json", "stop", 1, 1, 0, 1, null, "{\"raw\":1}", null) : validOrThrow(user))
                .run("p", runView(1), source(packet(1, 1)));
        assertEquals(2, count("SELECT COUNT(*) FROM judgement_attempt"));
        assertEquals("INVALID", text("SELECT outcome FROM judgement_attempt WHERE try_no=1"));
        assertEquals("{\"raw\":1}", text("SELECT response_json FROM judgement_attempt WHERE try_no=1"));
        assertTrue(text("SELECT validation_errors_json FROM judgement_attempt WHERE try_no=1").startsWith("["));
        assertEquals("OK", text("SELECT outcome FROM judgement_attempt WHERE try_no=2"));
        assertEquals(100, count("SELECT prompt_tokens FROM judgement_attempt WHERE try_no=2"));
    }

    @Test
    void failedHttpCallsAndExceptionsAreLoggedPerTry() throws Exception {
        runner(user -> new ChatClient.Completion(500, null, null, 0, 0, 0, 1, "req-x", "{\"error\":1}", "server error"))
                .run("p", runView(1), source(packet(1, 1)));
        assertEquals(JudgementRunner.MAX_TRIES, count("SELECT COUNT(*) FROM judgement_attempt WHERE outcome='HTTP_ERROR' AND http_status=500"));
        assertEquals("req-x", text("SELECT request_id FROM judgement_attempt WHERE try_no=1"));
    }

    @Test
    void aSplitChunkLogsTheAttemptsOfEachHalfUnderItsOwnName() throws Exception {
        runner(user -> user.split("\"itemId\"", -1).length > 2
                ? new ChatClient.Completion(200, "{\"decisions\": []}", "length", 1, 1, 0, 1, null, "{}", null) : validOrThrow(user))
                .run("p", runView(3), source(packet(1, 3)));
        assertEquals(3, count("SELECT COUNT(DISTINCT chunk_name) FROM judgement_attempt WHERE outcome='OK'"));
        assertTrue(count("SELECT COUNT(*) FROM judgement_attempt WHERE outcome='INVALID'") >= 2);
    }

    @Test
    void aValidAnswerStoresTheDecisionsTheItemSourcesAndTheUsage() throws Exception {
        String jobId = runner(JudgementRunnerTest::validOrThrow).run("X-1 only", runView(2), source(packet(1, 2)));
        JsonNode job = store.job(jobId);
        assertEquals("DONE", job.path("status").asText());
        assertEquals("t-1", job.path("promptVersion").asText());
        JsonNode document = job.path("documents").path(0);
        assertEquals("DONE", document.path("status").asText());
        assertEquals(1, document.path("chunksDone").asInt());
        assertEquals(2, document.path("counts").path("ASSIGN").asInt());
        assertEquals(2, document.path("counts").path("ASSIGN_HIGH").asInt());
        assertEquals(100, document.path("promptTokens").asInt());
        assertEquals(Map.of("X-1-001", "RI-1", "X-1-002", "RI-2"), store.itemSources(jobId, "X-1"));
        assertEquals(2, store.decisions(jobId, "X-1").size());
        assertEquals(1, calls.get());
    }

    @Test
    void anInvalidAnswerIsRetriedAndTheTriesAreRecorded() throws Exception {
        AtomicInteger n = new AtomicInteger();
        String jobId = runner(user -> n.incrementAndGet() == 1
                ? new ChatClient.Completion(200, "not json", "stop", 1, 1, 0, 1, null, "{}", null) : validOrThrow(user))
                .run("p", runView(1), source(packet(1, 1)));
        assertEquals("DONE", store.job(jobId).path("documents").path(0).path("status").asText());
        assertEquals(2, count("SELECT tries FROM judgement_chunk"));
        assertEquals(2, calls.get());
    }

    @Test
    void aChunkThatKeepsFailingIsSplitUntilTheSmallPartsSucceed() throws Exception {
        String jobId = runner(user -> user.split("\"itemId\"", -1).length > 2
                ? new ChatClient.Completion(200, "{\"decisions\": []}", "length", 1, 1, 0, 1, null, "{}", null) : validOrThrow(user))
                .run("p", runView(3), source(packet(1, 3)));
        JsonNode document = store.job(jobId).path("documents").path(0);
        assertEquals("DONE", document.path("status").asText());
        assertEquals(3, document.path("chunksTotal").asInt());
        assertEquals(3, document.path("chunksDone").asInt());
        assertEquals(3, store.decisions(jobId, "X-1").size());
        assertEquals(2, count("SELECT COUNT(*) FROM judgement_chunk WHERE status='SPLIT'"));
    }

    @Test
    void aChunkThatNeverSucceedsFailsTheDocumentButKeepsTheEvidence() throws Exception {
        String jobId = runner(user -> new ChatClient.Completion(500, null, null, 0, 0, 0, 1, "req-x", "{\"error\":1}", "server error"))
                .run("p", runView(1), source(packet(1, 1)));
        JsonNode document = store.job(jobId).path("documents").path(0);
        assertEquals("FAILED", document.path("status").asText());
        assertEquals("COMPLETED_WITH_ERRORS", store.job(jobId).path("status").asText());
        assertEquals(0, document.path("chunksDone").asInt());
        assertEquals(JudgementRunner.MAX_TRIES, count("SELECT tries FROM judgement_chunk"));
        assertEquals(500, count("SELECT http_status FROM judgement_chunk"));
        assertEquals(0, store.decisions(jobId, "X-1").size());
        assertTrue(store.job(jobId).path("documents").path(0).path("message").asText().contains("did not complete"));
    }

    @Test
    void aClientThatThrowsIsRetriedLikeAnHttpError() throws Exception {
        ChatClient client = (system, user, schemaName, schema) -> {
            calls.incrementAndGet();
            throw new IOException("network down");
        };
        LlmSettings settings = new LlmSettings("https://x.example/y", "k", "m", "low", 100, 10, 1);
        JudgementRunner runner = new JudgementRunner(store, settings, client,
                new PromptCatalog("t-1", "s", "system", MAPPER.createObjectNode()), PassSpec.PLACEMENT,
                new JudgementValidator(MAPPER), 0);
        String jobId = runner.run("p", runView(1), source(packet(1, 1)));
        assertEquals("FAILED", store.job(jobId).path("documents").path(0).path("status").asText());
        assertEquals(JudgementRunner.MAX_TRIES, calls.get());
        assertTrue(count("SELECT COUNT(*) FROM judgement_chunk WHERE error LIKE 'IOException%'") == 1);
        assertEquals(JudgementRunner.MAX_TRIES, count("SELECT COUNT(*) FROM judgement_attempt WHERE outcome='EXCEPTION' AND response_json IS NULL"));
    }

    private static ObjectNode extensionPacket(int count) {
        ObjectNode packet = MAPPER.createObjectNode();
        packet.putObject("document").put("code", "X-1");
        ArrayNode candidates = packet.putArray("candidates");
        for (int i = 1; i <= count; i++) {
            ObjectNode c = candidates.addObject();
            c.put("candId", "X-1-X" + String.format("%03d", i));
            c.put("ruleId", "R1");
            c.put("ruleName", "Rule one");
            c.put("T", 1);
            c.put("R", i + 1);
            c.putArray("cells").addObject().put("role", "Target").put("C", 2);
        }
        return packet;
    }

    private static ChatClient.Completion extensionAnswer(String userMessage) {
        try {
            JsonNode packet = MAPPER.readTree(userMessage.substring(userMessage.indexOf("PACKET:\n") + "PACKET:\n".length()));
            ArrayNode decisions = MAPPER.createArrayNode();
            for (JsonNode c : packet.path("candidates")) {
                ObjectNode d = decisions.addObject();
                d.put("candId", c.path("candId").asText());
                d.put("verdict", "ASSIGN");
                d.put("confidence", "HIGH");
                d.putArray("evidence").add("row looks like the examples");
                d.put("rationale", "r");
            }
            ObjectNode response = MAPPER.createObjectNode();
            response.set("decisions", decisions);
            return new ChatClient.Completion(200, response.toString(), "stop", 50, 10, 0, 3, null, "{}", null);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private JudgementRunner extensionRunner(Function<String, ChatClient.Completion> behavior) {
        ChatClient client = (system, user, schemaName, schema) -> {
            calls.incrementAndGet();
            return behavior.apply(user);
        };
        LlmSettings settings = new LlmSettings("https://x.example/y", "k", "test-model", "low", 100, 10, 2);
        PromptCatalog prompts = new PromptCatalog("ext-1", "ext_check", "system", MAPPER.createObjectNode());
        return new JudgementRunner(store, settings, client, prompts, PassSpec.EXTENSION,
                new com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionValidator(MAPPER), 0);
    }

    @Test
    void anExtensionJobRecordsItsPassKindItsBaseJobAndTheCandidateDecisions() throws Exception {
        store.createJob("fj-base", "p", "kz-1", "h", "m", "e", "PLACEMENT", null);
        String jobId = extensionRunner(JudgementRunnerTest::extensionAnswer).run("ext", runView(2),
                (code, run) -> List.of(new PacketSource.Chunk("X-1_ext_chunk01", extensionPacket(2))), "fj-base");
        JsonNode job = store.job(jobId);
        assertEquals("EXTENSION", job.path("passKind").asText());
        assertEquals("fj-base", job.path("baseJobId").asText());
        assertEquals("ext-1", job.path("promptVersion").asText());
        assertEquals("DONE", job.path("documents").path(0).path("status").asText());
        assertEquals(2, job.path("documents").path(0).path("counts").path("ASSIGN").asInt());
        assertEquals(List.of("X-1-X001", "X-1-X002"), store.decisions(jobId, "X-1").stream().map(d -> d.path("itemId").asText()).toList());
        assertEquals(Map.of(), store.itemSources(jobId, "X-1"));
        assertEquals(jobId, store.latestJobId("r1", "EXTENSION"));
        assertEquals(null, store.latestJobId("r1", "PLACEMENT"));
    }

    @Test
    void aFailingExtensionChunkIsSplitByCandidates() throws Exception {
        String jobId = extensionRunner(user -> user.split("\"candId\"", -1).length > 2
                ? new ChatClient.Completion(200, "{\"decisions\": []}", "length", 1, 1, 0, 1, null, "{}", null)
                : extensionAnswer(user))
                .run("ext", runView(1), (code, run) -> List.of(new PacketSource.Chunk("X-1_ext_chunk01", extensionPacket(3))));
        JsonNode document = store.job(jobId).path("documents").path(0);
        assertEquals("DONE", document.path("status").asText());
        assertEquals(3, store.decisions(jobId, "X-1").size());
        assertEquals(2, count("SELECT COUNT(*) FROM judgement_chunk WHERE status='SPLIT'"));
    }

    @Test
    void aMarkupJobStoresOneDecisionPerEntryOfTheWindowAndNeverSplitsIt() throws Exception {
        ObjectNode packet = MAPPER.createObjectNode();
        packet.putObject("document").put("code", "X-1").put("T", 1).put("windowId", "X-1-T01-W1").put("judgeFromR", 2).put("judgeToR", 3);
        ArrayNode rows = packet.putObject("target").putArray("rows");
        rows.addObject().put("R", 1).putArray("cells").add("Question").add("Answer");
        rows.addObject().put("R", 2).putArray("cells").add("Q1").add("");
        rows.addObject().put("R", 3).putArray("cells").add("Q2").add("");
        String answer = "{\"tables\": [{\"T\": 1, \"controls\": [{\"R\": 2, \"C\": 2, \"kind\": \"TEXT\", \"cloneFrom\": null,"
                + " \"confidence\": \"HIGH\", \"evidence\": []}], \"hierarchy\": [{\"R\": 3, \"parentR\": 2, \"level\": 1,"
                + " \"confidence\": \"LOW\", \"evidence\": []}]}]}";
        ChatClient client = (system, user, schemaName, schema) -> {
            calls.incrementAndGet();
            return new ChatClient.Completion(200, answer, "stop", 30, 5, 0, 2, null, "{}", null);
        };
        LlmSettings settings = new LlmSettings("https://x.example/y", "k", "test-model", "low", 100, 10, 2);
        JudgementRunner runner = new JudgementRunner(store, settings, client,
                new PromptCatalog("mk-1", "markup_check", "system", MAPPER.createObjectNode()), PassSpec.MARKUP,
                new com.knowledgecoach.kb.assigner.rulematcher.markup.MarkupValidator(MAPPER), 0);

        String jobId = runner.run("markup", runView(1), (code, run) -> List.of(new PacketSource.Chunk("X-1-T01-W1_mk", packet)));

        JsonNode job = store.job(jobId);
        assertEquals("MARKUP", job.path("passKind").asText());
        assertEquals("DONE", job.path("documents").path(0).path("status").asText());
        assertEquals(1, job.path("documents").path(0).path("counts").path("CONTROL").asInt());
        assertEquals(1, job.path("documents").path(0).path("counts").path("HIERARCHY").asInt());
        assertEquals(0, job.path("documents").path(0).path("counts").path("UNUSABLE").asInt());
        assertEquals(List.of("X-1-T01-W1.c2.2", "X-1-T01-W1.h3"),
                store.decisions(jobId, "X-1").stream().map(d -> d.path("itemId").asText()).sorted().toList());
        assertEquals(1, calls.get());
        assertEquals(jobId, store.latestJobId("r1", "MARKUP"));
    }

    @Test
    void aMarkupWindowThatKeepsFailingEndsFailedAndIsNotSplit() throws Exception {
        ObjectNode packet = MAPPER.createObjectNode();
        packet.putObject("document").put("code", "X-1").put("T", 1).put("windowId", "X-1-T01-W1").put("judgeFromR", 2).put("judgeToR", 3);
        ChatClient client = (system, user, schemaName, schema) -> {
            calls.incrementAndGet();
            return new ChatClient.Completion(200, "{\"tables\": []}", "stop", 1, 1, 0, 1, null, "{}", null);
        };
        LlmSettings settings = new LlmSettings("https://x.example/y", "k", "test-model", "low", 100, 10, 2);
        JudgementRunner runner = new JudgementRunner(store, settings, client,
                new PromptCatalog("mk-1", "markup_check", "system", MAPPER.createObjectNode()), PassSpec.MARKUP,
                new com.knowledgecoach.kb.assigner.rulematcher.markup.MarkupValidator(MAPPER), 0);

        String jobId = runner.run("markup", runView(1), (code, run) -> List.of(new PacketSource.Chunk("X-1-T01-W1_mk", packet)));

        assertEquals("COMPLETED_WITH_ERRORS", store.job(jobId).path("status").asText());
        assertEquals("FAILED", store.job(jobId).path("documents").path(0).path("status").asText());
        assertEquals(JudgementRunner.MAX_TRIES, calls.get());
        assertEquals(0, count("SELECT COUNT(*) FROM judgement_chunk WHERE status='SPLIT'"));
        assertEquals(1, count("SELECT COUNT(*) FROM judgement_chunk WHERE status='FAILED'"));
    }
}
