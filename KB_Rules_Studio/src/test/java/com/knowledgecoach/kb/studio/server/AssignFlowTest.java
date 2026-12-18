package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.TitleStore;
import com.knowledgecoach.kb.studio.instructions.InstructionService;
import com.knowledgecoach.kb.studio.instructions.InstructionStore;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The whole Assign rules flow over HTTP, with the processor and assigner replaced by FakeLauncher. */
class AssignFlowTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final FakeLauncher launcher = new FakeLauncher();
    private final List<Path> opened = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Path dir;
    private Path source;
    private StudioConfig config;
    private StudioServer server;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception {
        dir = temp;
        Path assigner = temp.resolve("assigner");
        Path processor = temp.resolve("processor");
        config = InstructionSnapshotTest.config(temp);
        touch(processor.resolve("JavaCode/target/kb-input-package-processor.jar"));
        touch(assigner.resolve("KB_Config/parent_ranking.json"));
        touch(assigner.resolve("KB_Config/rule_mapping.json"));
        Files.writeString(temp.resolve("azure.config"), "endpoint=https://example.openai.azure.com\napiKey=SECRET-KEY-123\n");
        source = temp.resolve("package");
        touch(source.resolve("Html/100 Folder/AID-837 Var Int Entities.html"));
        touch(source.resolve("Html/100 Folder/AID-841 Other form.html"));
        InstructionService instructions = new InstructionService(config, new InstructionStore(StudioDatabase.open(temp.resolve("work").resolve("studio.db")), MAPPER),
                new FakeLauncher(), MAPPER);
        instructions.importPrompts("ann");
        InstructionSnapshotTest.seedCards(instructions);
        server = StudioServer.start(config, Map.of(), launcher, opened::add);
    }

    @AfterEach
    void stop() {
        launcher.release.countDown();
        server.close();
    }

    private static void touch(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + server.port())
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + server.port())
                .method("DELETE", HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private String await(String jobId) throws Exception {
        for (int i = 0; i < 400; i++) {
            String status = json(get("/api/v1/jobs/" + jobId), 200).path("status").asText();
            if (!status.equals("QUEUED") && !status.equals("RUNNING")) return status;
            Thread.sleep(25);
        }
        throw new AssertionError("Job " + jobId + " did not finish");
    }

    private String registerAndPrepare() throws Exception {
        JsonNode created = json(post("/api/v1/titles", "{\"name\":\"2025 CIRA\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}"), 202);
        assertEquals("DONE", await(created.path("jobId").asText()));
        return created.path("titleId").asText();
    }

    private static String target(String title, String code) {
        return "/api/v1/titles/" + title + "/targets/" + code;
    }

    private String stage(String title, String code) throws Exception {
        return json(get(target(title, code)), 200).path("stage").asText();
    }

    private void confirm(String title, String code, String form) throws Exception {
        String job = json(post(target(title, code) + "/parent", "{\"confirm\":\"" + form + "\",\"analyst\":\"ann\",\"rationale\":\"same form\"}"), 202).path("jobId").asText();
        assertEquals("DONE", await(job));
    }

    @Test
    void aTitleIsPreparedAndItsDocumentsListed() throws Exception {
        String title = registerAndPrepare();

        assertEquals("2025-cira", title);
        JsonNode record = json(get("/api/v1/titles/" + title), 200);
        assertEquals("READY", record.path("status").asText());
        assertEquals(2, record.path("documents").asInt());
        JsonNode targets = json(get("/api/v1/titles/" + title + "/targets"), 200).path("targets");
        assertEquals(List.of("AID-837", "AID-841"), List.of(targets.get(0).path("code").asText(), targets.get(1).path("code").asText()));
        assertTrue(targets.get(0).path("htmlPath").asText().endsWith("AID-837 Var Int Entities.html"));
        assertEquals("NEW", targets.get(0).path("stage").asText());
        assertEquals(1, json(get("/api/v1/titles"), 200).path("titles").size());

        List<String> call = launcher.lastCall("process");
        assertEquals("2025-cira", FakeLauncher.arg(call, "--package"));
        assertTrue(call.contains("--force"));
        assertEquals(dir.resolve("assigner/KB_Config/catalogs/Rule_Catalog.json").toString(), FakeLauncher.arg(call, "--catalog"), "the processor reads the assigner's catalog");
        assertFalse(Files.exists(source.resolve("KB_OutputResults")), "the source folder is never written");
        Path copy = dir.resolve("work/titles/2025-cira/root/KB_InputPackages/2025-cira_input/Html/100 Folder/AID-837 Var Int Entities.html");
        assertTrue(Files.readString(copy).contains("<script id=\"rules\" type=\"application/json\">[]</script>"), "the copy gets an empty rules script");
        assertEquals("x", Files.readString(source.resolve("Html/100 Folder/AID-837 Var Int Entities.html")), "the source stays as it was");
    }

    @Test
    void badTitlesAreRefused() throws Exception {
        String ok = MAPPER.writeValueAsString(source.toString());
        assertEquals(400, post("/api/v1/titles", "{\"name\":\"x\",\"sourcePath\":\"relative/folder\"}").statusCode());
        assertEquals(400, post("/api/v1/titles", "{\"name\":\"x\",\"sourcePath\":" + MAPPER.writeValueAsString(dir.toString()) + "}").statusCode());
        assertEquals(400, post("/api/v1/titles", "{\"name\":\"  \",\"sourcePath\":" + ok + "}").statusCode());
        assertEquals(400, post("/api/v1/titles", "{\"name\":\"!!!\",\"sourcePath\":" + ok + "}").statusCode());
        assertEquals(404, get("/api/v1/titles/nope").statusCode());
        assertEquals(404, get("/api/v1/titles/..%2Fetc").statusCode());

        registerAndPrepare();
        assertEquals(409, post("/api/v1/titles", "{\"name\":\"2025 CIRA\",\"sourcePath\":" + ok + "}").statusCode());
    }

    @Test
    void aFailedProcessorLeavesTheTitleFailedAndCanBeRetried() throws Exception {
        launcher.exitCodes.put("process", 3);
        JsonNode created = json(post("/api/v1/titles", "{\"name\":\"Retry\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}"), 202);
        assertEquals("FAILED", await(created.path("jobId").asText()));
        JsonNode failed = json(get("/api/v1/titles/retry"), 200);
        assertEquals("FAILED", failed.path("status").asText());
        assertTrue(failed.path("message").asText().contains("FAILED: 1 blocking inventory issue(s)"), failed.path("message").asText());
        assertTrue(failed.path("message").asText().contains("First issues: Expected at most one HTML artifact for X"));

        launcher.exitCodes.remove("process");
        assertEquals("DONE", await(json(post("/api/v1/titles/retry/prepare", "{}"), 202).path("jobId").asText()));
        assertEquals("READY", json(get("/api/v1/titles/retry"), 200).path("status").asText());
    }

    @Test
    void parentsAreRankedConfirmedAndRulesAssigned() throws Exception {
        String title = registerAndPrepare();

        assertEquals(409, post(target(title, "AID-837") + "/assign", "{}").statusCode(), "assigning needs a confirmed parent");
        assertEquals(404, get(target(title, "AID-837") + "/parent").statusCode());

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/rank-parents", "{}"), 202).path("jobId").asText()));
        JsonNode ranked = json(get(target(title, "AID-837")), 200);
        assertEquals("PARENT_RANKED", ranked.path("stage").asText());
        assertEquals("RECOMMENDED", ranked.path("parentMode").asText());
        assertEquals("RECOMMENDED", json(get(target(title, "AID-837") + "/parent"), 200).path("mode").asText());
        assertEquals(409, post(target(title, "AID-837") + "/assign", "{}").statusCode(), "a recommendation is not a confirmation");

        confirm(title, "AID-837", "AID-841");
        JsonNode confirmed = json(get(target(title, "AID-837")), 200);
        assertEquals("PARENT_CONFIRMED", confirmed.path("stage").asText());
        assertEquals("AID-841", confirmed.path("parentForm").asText());
        List<String> select = launcher.lastCall("select-parent");
        assertEquals("AID-841", FakeLauncher.arg(select, "--confirm"));
        assertEquals("ann", FakeLauncher.arg(select, "--analyst"));

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        assertEquals(List.of("process", "select-parent", "select-parent", "purge-runs", "match-rules", "judge", "extend", "suggest", "markup", "consolidate"), launcher.subs());
        JsonNode assigned = json(get(target(title, "AID-837")), 200);
        assertEquals("ASSIGNED", assigned.path("stage").asText());
        assertEquals("2 of 3 items analyzed (pass 1 + pass 2)", assigned.path("message").asText());
        String runId = assigned.path("dynamic").path("runId").asText();
        assertTrue(runId.startsWith("studiodyn-2025-cira-AID-837-"));
        for (String sub : List.of("match-rules", "judge", "extend", "suggest", "markup", "consolidate")) assertEquals(runId, FakeLauncher.arg(launcher.lastCall(sub), "--run-id"));
        List<String> markup = launcher.lastCall("markup");
        JsonNode siblings = MAPPER.readTree(Files.readString(Path.of(FakeLauncher.arg(launcher.lastCall("match-rules"), "--siblings")))).path("siblings");
        assertEquals(1, siblings.size(), "only a document with a confirmed KB parent is listed");
        assertEquals("AID-837", siblings.get(0).path("code").asText());
        assertEquals(301, siblings.get(0).path("parentDocumentId").asInt());
        assertTrue(siblings.get(0).path("target").asText().endsWith("AID-837_enriched.json"));
        assertTrue(siblings.get(0).path("html").asText().endsWith("AID-837 Var Int Entities.html"));
        assertEquals(dir.resolve("kb.db").toString(), FakeLauncher.arg(markup, "--kb-db"));
        assertTrue(FakeLauncher.arg(markup, "--target").endsWith("AID-837_enriched.json"));
        assertEquals(config.azureConfig().toString(), FakeLauncher.arg(markup, "--config"));
        assertEquals(config.ruleMapping().toString(), FakeLauncher.arg(markup, "--rule-mapping"), "markup merges the passes as consolidate does");
        assertEquals("MEDIUM", FakeLauncher.arg(markup, "--markup-controls-confidence"), "MEDIUM is the Studio default");
        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("consolidate"), "--markup-controls-confidence"));
        assertEquals(config.azureConfig().toString(), FakeLauncher.arg(launcher.lastCall("suggest"), "--config"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("suggest"), "--target").endsWith("AID-837_enriched.json"));
        assertEquals(FakeLauncher.arg(launcher.lastCall("judge"), "--rule-cards"), FakeLauncher.arg(launcher.lastCall("suggest"), "--rule-cards"));
        assertEquals(config.azureConfig().toString(), FakeLauncher.arg(launcher.lastCall("judge"), "--config"));
        assertEquals(config.ruleMapping().toString(), FakeLauncher.arg(launcher.lastCall("consolidate"), "--rule-mapping"));
        assertEquals(dir.resolve("kb.db").toString(), FakeLauncher.arg(launcher.lastCall("consolidate"), "--kb-db"), "the run stores its KB source rules");
        assertTrue(FakeLauncher.arg(launcher.lastCall("consolidate"), "--target").endsWith("AID-837_enriched.json"), "the engine agreement needs the target");

        JsonNode result = json(get(target(title, "AID-837") + "/result"), 200);
        assertEquals(2, result.path("summary").path("applied").asInt());
        assertEquals(404, get(target(title, "AID-841") + "/result").statusCode());
    }

    @Test
    void aResultFromBeforeTheEngineComparisonIsCompletedOnTheFirstRead() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();
        Path file = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic/consolidated/" + runId + "/AID-837.consolidated.json");
        Files.writeString(file, "{\"schema\":\"consolidated/1\",\"documentCode\":\"AID-837\",\"items\":[],\"summary\":{\"items\":3,\"applied\":2}}");
        long before = launcher.subs().stream().filter("consolidate"::equals).count();

        assertTrue(json(get(target(title, "AID-837") + "/result"), 200).path("summary").has("byAgreement"));
        assertEquals(before + 1, launcher.subs().stream().filter("consolidate"::equals).count(), "consolidated again from the run database");
        assertTrue(FakeLauncher.arg(launcher.lastCall("consolidate"), "--target").endsWith("AID-837_enriched.json"));

        json(get(target(title, "AID-837") + "/result"), 200);
        assertEquals(before + 1, launcher.subs().stream().filter("consolidate"::equals).count(), "a completed result is not made again");
    }

    @Test
    void theResultsOfAllDocumentsAreSummarisedWithoutChangingAnything() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();
        Path file = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic/consolidated/" + runId + "/AID-837.consolidated.json");
        Files.writeString(file, "{\"schema\":\"consolidated/1\",\"documentCode\":\"AID-837\",\"items\":[{\"itemId\":\"AID-837-001\"}],"
                + "\"summary\":{\"items\":10,\"applied\":6,\"notApplied\":{\"PLACEMENT:UNCERTAIN\":2,\"EXTENSION:UNCERTAIN\":1,\"PLACEMENT:REJECT\":1},"
                + "\"lowConfidenceApplied\":2,\"byAgreement\":{\"AGREE\":4,\"DISAGREE\":3},\"markupControlsApplied\":5,\"markupControlsForReview\":1,"
                + "\"suggestions\":7,\"inputCellsWithoutRule\":4}}");
        long consolidations = launcher.subs().stream().filter("consolidate"::equals).count();
        String before = Files.readString(file);

        JsonNode summary = json(get("/api/v1/titles/" + title + "/results-summary"), 200);

        assertEquals(1, summary.path("documents").size());
        JsonNode row = summary.path("documents").get(0);
        assertEquals("AID-837", row.path("code").asText());
        assertEquals("AID-841", row.path("parentForm").asText());
        assertEquals(10, row.path("items").asInt());
        assertEquals(4, row.path("notApplied").asInt());
        assertEquals(3, row.path("unsure").asInt(), "both passes count");
        assertEquals(1, row.path("rejected").asInt());
        assertEquals(0, row.path("duplicates").asInt());
        assertEquals(0, row.path("otherNotApplied").asInt());
        assertEquals(2, row.path("lowApplied").asInt());
        assertEquals(3, row.path("differ").asInt());
        assertEquals(5, row.path("markupApplied").asInt());
        assertEquals(7, row.path("suggestions").asInt());
        assertEquals(4, row.path("inputCellsWithoutRule").asInt());
        assertTrue(row.path("seconds").isNull(), "no run database in this test, so no model time");
        assertTrue(row.path("promptTokens").isNull() && row.path("completionTokens").isNull(), "no run data is not zero tokens");
        assertEquals(10, summary.path("totals").path("items").asInt());
        assertEquals(1, summary.path("waiting").size());
        assertEquals("AID-841", summary.path("waiting").get(0).path("code").asText());
        assertEquals(consolidations, launcher.subs().stream().filter("consolidate"::equals).count(), "reading the summary starts no tool");
        assertEquals(before, Files.readString(file), "the result file is only read");
        assertEquals(404, get("/api/v1/titles/nope/results-summary").statusCode());
        assertEquals(404, get("/api/v1/titles/..%2Fetc/results-summary").statusCode());
        assertEquals(400, get("/api/v1/titles/" + title + "/results-summary?mode=bogus").statusCode());
        assertEquals(2, json(get("/api/v1/titles/" + title + "/results-summary?mode=static"), 200).path("waiting").size(), "a Static result is read from the document's own run, and there is none");
    }

    @Test
    void modelTimeAndTokensComeFromTheRunDatabaseAndAnUnreadableOrOldResultIsHandled() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();
        Path file = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic/consolidated/" + runId + "/AID-837.consolidated.json");
        Files.writeString(file, "{\"schema\":\"consolidated/1\",\"items\":[],\"summary\":{\"items\":4,\"applied\":3}}");
        Files.createDirectories(config.runDb().getParent());
        RunDatabase.open(config.runDb());
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + config.runDb()); Statement s = c.createStatement()) {
            for (String[] pass : new String[][] {{"jp", "PLACEMENT", "2026-12-17T21:00:00.0Z", "2026-12-17T21:05:00.0Z", "100", "40"},
                {"jm", "MARKUP", "2026-12-17T21:06:00.0Z", "2026-12-17T21:08:00.0Z", "10", "5"}}) {
                s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind) VALUES('" + pass[0] + "','DONE','" + pass[2] + "','" + pass[1] + "')");
                s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status, items, chunks_total, chunks_done, started_at, finished_at)"
                        + " VALUES('" + pass[0] + "','AID-837',1,'" + runId + "','DONE',4,1,1,'" + pass[2] + "','" + pass[3] + "')");
                s.execute("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status, prompt_tokens, completion_tokens)"
                        + " VALUES('" + pass[0] + "','AID-837',1,'c1','DONE'," + pass[4] + "," + pass[5] + ")");
            }
        }

        JsonNode summary = json(get("/api/v1/titles/" + title + "/results-summary"), 200);

        JsonNode row = summary.path("documents").get(0);
        assertEquals(480, row.path("seconds").asInt(), "from the first pass start to the last pass end");
        assertEquals(110, row.path("promptTokens").asLong());
        assertEquals(45, row.path("completionTokens").asLong());
        assertTrue(row.path("differ").isNull(), "a result from before the engine comparison has no comparison");
        assertEquals(480, summary.path("totals").path("seconds").asInt());
        assertEquals(110, summary.path("totals").path("promptTokens").asLong());
        assertFalse(summary.path("totals").has("differ"), "nothing to add up");

        Files.writeString(file, "{\"schema\":\"consolidated/1\",\"items\":[]}");
        JsonNode noSummary = json(get("/api/v1/titles/" + title + "/results-summary"), 200);
        assertEquals(0, noSummary.path("documents").size());
        assertEquals("result not readable", noSummary.path("waiting").get(0).path("stage").asText());
        Files.writeString(file, "{ this is not json");
        assertEquals(200, get("/api/v1/titles/" + title + "/results-summary").statusCode(), "one broken file does not fail the table");
        Files.delete(file);
        assertEquals(0, json(get("/api/v1/titles/" + title + "/results-summary"), 200).path("documents").size());
    }

    @Test
    void anAssignmentCanBeExportedAfterItsKbDatabaseIsGone() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        Files.delete(dir.resolve("kb.db"));

        JsonNode summary = json(post(target(title, "AID-837") + "/export", "{}"), 200);

        assertEquals(2, summary.path("rulesExported").asInt());
        assertFalse(launcher.lastCall("export-cms").contains("--kb-db"), "no KB file, so none is given");
    }

    @Test
    void theCmsFileIsExportedAndDownloaded() throws Exception {
        String title = registerAndPrepare();
        assertEquals(409, post(target(title, "AID-837") + "/export", "{}").statusCode(), "nothing assigned yet");
        assertEquals(404, get(target(title, "AID-837") + "/export/file").statusCode());
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        JsonNode summary = json(post(target(title, "AID-837") + "/export", "{}"), 200);
        assertEquals(2, summary.path("rulesExported").asInt());
        assertTrue(FakeLauncher.arg(launcher.lastCall("export-cms"), "--html").endsWith("AID-837 Var Int Entities.html"));

        HttpResponse<String> file = get(target(title, "AID-837") + "/export/file");
        assertEquals(200, file.statusCode());
        assertEquals("<html>exported</html>", file.body());
        assertEquals("attachment; filename=\"AID-837 Var Int Entities.html\"", file.headers().firstValue("Content-Disposition").orElse(null));
    }

    @Test
    void parentDecisionInputsAreChecked() throws Exception {
        String title = registerAndPrepare();
        String path = target(title, "AID-837") + "/parent";

        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"rationale\":\"r\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"analyst\":\"ann\"}").statusCode());
        assertEquals(400, post(path, "{\"analyst\":\"ann\",\"rationale\":\"r\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"--evil\",\"analyst\":\"ann\",\"rationale\":\"r\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID 841\",\"analyst\":\"ann\",\"rationale\":\"r\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"analyst\":\"--ann\",\"rationale\":\"r\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"analyst\":\"ann\",\"rationale\":\"line\\nbreak\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"analyst\":\"ann\",\"rationale\":\"x\\\" --no-valid-parent \\\"y\"}").statusCode());
        assertEquals(400, post(path, "{\"confirm\":\"AID-841\",\"noValidParent\":true,\"analyst\":\"ann\",\"rationale\":\"r\"}").statusCode());
        assertEquals(404, post(target(title, "NOPE-1") + "/parent", "{}").statusCode());
        assertEquals(404, post(target(title, "..") + "/rank-parents", "{}").statusCode());
        assertTrue(launcher.calls.stream().noneMatch(c -> FakeLauncher.sub(c).equals("select-parent")), "no tool ran for a bad request");
    }

    @Test
    void noValidParentIsRecordedAndBlocksAssignment() throws Exception {
        String title = registerAndPrepare();

        String job = json(post(target(title, "AID-841") + "/parent", "{\"noValidParent\":true,\"analyst\":\"ann\",\"rationale\":\"new form\"}"), 202).path("jobId").asText();
        assertEquals("DONE", await(job));

        assertEquals("NO_VALID_PARENT", stage(title, "AID-841"));
        assertTrue(launcher.lastCall("select-parent").contains("--no-valid-parent"));
        assertEquals(409, post(target(title, "AID-841") + "/assign", "{}").statusCode());
    }

    @Test
    void aSecondActionOnTheSameDocumentIsRefusedWhileOneRuns() throws Exception {
        String title = registerAndPrepare();
        launcher.blockOn = "select-parent";
        String first = json(post(target(title, "AID-837") + "/rank-parents", "{}"), 202).path("jobId").asText();

        for (int i = 0; i < 100 && !launcher.subs().contains("select-parent"); i++) Thread.sleep(20);
        assertTrue(json(get(target(title, "AID-837")), 200).path("busy").asBoolean());
        assertEquals(first, json(get(target(title, "AID-837")), 200).path("jobId").asText(), "the UI follows the running job by this id");
        assertEquals(409, post(target(title, "AID-837") + "/rank-parents", "{}").statusCode());
        launcher.release.countDown();
        assertEquals("DONE", await(first));
        assertFalse(json(get(target(title, "AID-837")), 200).path("busy").asBoolean());
    }

    @Test
    void assigningNeedsAConfiguredModel() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        Files.writeString(config.azureConfig(), "endpoint=https://example.openai.azure.com\n");

        HttpResponse<String> response = post(target(title, "AID-837") + "/assign", "{}");

        assertEquals(409, response.statusCode());
        assertTrue(response.body().contains("Azure OpenAI is not configured"));
        assertFalse(response.body().contains("SECRET-KEY-123"));
    }

    @Test
    void aFailingStepFailsTheJobAndTheStageWithItsName() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.exitCodes.put("judge", 1);

        assertEquals("FAILED", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        JsonNode failed = json(get(target(title, "AID-837")), 200);
        assertEquals("PARENT_CONFIRMED", failed.path("stage").asText(), "the stage is given back");
        assertEquals("FAILED", failed.path("dynamic").path("state").asText());
        assertTrue(failed.path("dynamic").path("message").asText().contains("Judge (LLM pass 1) failed with exit code 1"));
        assertFalse(launcher.subs().contains("extend"), "later steps do not run");
        assertFalse(json(get(target(title, "AID-837")), 200).path("busy").asBoolean());
    }

    @Test
    void theResultAndExportLocationsAreShownAndTheirFoldersCanBeOpened() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals(409, post(target(title, "AID-837") + "/open-folder", "{\"what\":\"result\"}").statusCode(), "nothing assigned yet");
        assertEquals(0, json(get(target(title, "AID-837") + "/files"), 200).size(), "no run, no paths");
        assertEquals(404, get(target(title, "NOPE-1") + "/files").statusCode());
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();
        Path work = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic");

        JsonNode files = json(get(target(title, "AID-837") + "/files"), 200);
        assertEquals(work.resolve("consolidated/" + runId + "/AID-837.consolidated.json").toString(), files.path("result").path("path").asText());
        assertTrue(files.path("result").path("exists").asBoolean());
        assertEquals(work.resolve("export/" + runId + "/AID-837 Var Int Entities.html").toString(), files.path("export").path("path").asText());
        assertFalse(files.path("export").path("exists").asBoolean(), "not exported yet");

        assertEquals(200, post(target(title, "AID-837") + "/open-folder", "{\"what\":\"result\"}").statusCode());
        assertEquals(List.of(Path.of(files.path("result").path("path").asText())), opened, "the result file is selected");
        assertEquals(409, post(target(title, "AID-837") + "/open-folder", "{\"what\":\"export\"}").statusCode(), "no export folder yet");
        assertEquals(400, post(target(title, "AID-837") + "/open-folder", "{\"what\":\"C:/Windows\"}").statusCode());
        assertEquals(400, post(target(title, "AID-837") + "/open-folder", "{}").statusCode());
        assertEquals(1, opened.size(), "a refused request opens nothing");

        assertEquals(200, post(target(title, "AID-837") + "/export", "{}").statusCode());
        assertTrue(json(get(target(title, "AID-837") + "/files"), 200).path("export").path("exists").asBoolean());
        assertEquals(200, post(target(title, "AID-837") + "/open-folder", "{\"what\":\"export\"}").statusCode());
        assertEquals(Path.of(files.path("export").path("path").asText()), opened.get(1));
    }

    @Test
    void progressOfTheModelPassesIsReadFromTheRunDatabaseWithoutCreatingIt() throws Exception {
        String title = registerAndPrepare();
        assertEquals(404, get(target(title, "NOPE-1") + "/progress").statusCode());
        confirm(title, "AID-837", "AID-841");
        assertEquals(0, json(get(target(title, "AID-837") + "/progress"), 200).path("passes").size(), "no run yet");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        assertFalse(Files.exists(config.runDb()), "asking for progress never creates the run database");
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();

        com.knowledgecoach.kb.assigner.common.RunDatabase.open(config.runDb());
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + config.runDb()); java.sql.Statement s = c.createStatement()) {
            s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind) VALUES('j1','RUNNING','2026-12-11T10:00:00Z','PLACEMENT')");
            s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status, items, chunks_total, chunks_done) VALUES('j1','AID-837',1,'" + runId + "','RUNNING',62,4,1)");
        }

        JsonNode placement = json(get(target(title, "AID-837") + "/progress"), 200).path("passes").path("PLACEMENT");
        assertEquals(1, placement.path("chunksDone").asInt());
        assertEquals(4, placement.path("chunksTotal").asInt());
        assertEquals(62, placement.path("items").asInt());

        assertFalse(json(get(target(title, "AID-837") + "/progress"), 200).has("extensionScreening"), "an older run has no screening file");
        Path screening = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic/packets/" + runId + "/extension/extension-screening.json");
        Files.createDirectories(screening.getParent());
        Files.writeString(screening, "{\"ruleGroups\":12,\"tooFewKbRows\":9,\"tooSparse\":3,\"candidateRows\":0,\"minKbRows\":3,\"density\":0.9}");
        JsonNode shown = json(get(target(title, "AID-837") + "/progress"), 200).path("extensionScreening");
        assertEquals(12, shown.path("ruleGroups").asInt());
        assertEquals(9, shown.path("tooFewKbRows").asInt());
    }

    @Test
    void theModelCallsOfAPassAreReadFromTheRunDatabaseAndTheirRoutesAreChecked() throws Exception {
        String title = registerAndPrepare();
        assertEquals(404, get(target(title, "NOPE-1") + "/llm-calls").statusCode());
        confirm(title, "AID-837", "AID-841");
        assertEquals(0, json(get(target(title, "AID-837") + "/llm-calls"), 200).path("passes").size(), "no run yet");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();

        com.knowledgecoach.kb.assigner.common.RunDatabase.open(config.runDb());
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + config.runDb()); java.sql.Statement s = c.createStatement()) {
            s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind, prompt_version, model, effort) VALUES('j1','DONE','2026-12-11T10:00:00Z','PLACEMENT','kz-2','m','low')");
            s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status) VALUES('j1','AID-837',1,'" + runId + "','DONE')");
            s.execute("INSERT INTO judgement_job_request VALUES('j1','SYS','Document AID-837. PACKET:\n','final_judgement','{}','{\"model\":\"m\"}','2026-12-11T10:00:00Z')");
            s.execute("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status, tries, packet_json, response_json) VALUES('j1','AID-837',1,'c1','DONE',1,'{\"items\":[]}','{\"decisions\":[]}')");
            s.execute("INSERT INTO judgement_attempt(job_id, document_code, attempt, chunk_name, try_no, started_at, outcome, response_json) VALUES('j1','AID-837',1,'c1',1,'2026-12-11T10:00:01Z','OK','{\"decisions\":[]}')");
        }

        String base = target(title, "AID-837") + "/llm-calls";
        JsonNode list = json(get(base), 200);
        assertEquals("c1", list.path("passes").path("PLACEMENT").path("packets").path(0).path("chunk").asText());
        assertEquals("SYS", json(get(base + "/judge/system-prompt"), 200).path("text").asText());
        JsonNode detail = json(get(base + "/judge/c1"), 200);
        assertEquals("OK", detail.path("attempts").path(0).path("outcome").asText());
        assertEquals("Document AID-837. PACKET:\n", detail.path("request").path("userMessagePrefix").asText());
        assertEquals(404, get(base + "/judge/c9").statusCode());
        assertEquals(404, get(base + "/bogus/c1").statusCode());
        assertEquals(404, get(base + "/extend/system-prompt").statusCode(), "that pass has not run");
        assertEquals(400, get(base + "/judge/bad%20name").statusCode());
    }

    @Test
    void aFailingSuggestionStepDoesNotFailTheAssignment() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.exitCodes.put("suggest", 1);

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        JsonNode assigned = json(get(target(title, "AID-837")), 200);
        assertEquals("ASSIGNED", assigned.path("stage").asText());
        assertEquals("2 of 3 items analyzed (pass 1 + pass 2)", assigned.path("message").asText());
        assertTrue(launcher.subs().contains("consolidate"), "the result is still made");
    }

    @Test
    void aFailingMarkupStepDoesNotFailTheAssignmentEither() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.exitCodes.put("markup", 1);

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        assertEquals("ASSIGNED", json(get(target(title, "AID-837")), 200).path("stage").asText());
        assertTrue(launcher.subs().contains("consolidate"), "the result is made without controls and child rows");
    }

    @Test
    void theMediumOptionReachesMarkupAndConsolidateAndALaterExportKeepsIt() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{\"markupMedium\":true}"), 202).path("jobId").asText()));

        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("markup"), "--markup-controls-confidence"));
        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("consolidate"), "--markup-controls-confidence"));
        String runId = json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText();
        Path file = dir.resolve("work/titles/" + title + "/work/AID-837/dynamic/consolidated/" + runId + "/AID-837.consolidated.json");
        Files.writeString(file, "{\"schema\":\"consolidated/1\",\"documentCode\":\"AID-837\",\"items\":[],\"policy\":{\"markupControlsConfidence\":\"MEDIUM\"},"
                + "\"summary\":{\"items\":3,\"applied\":2,\"byAgreement\":{}}}");

        assertEquals(200, post(target(title, "AID-837") + "/export", "{}").statusCode());
        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("export-cms"), "--markup-controls-confidence"), "an export uses the confidence the result was made with");
        assertTrue(Files.isRegularFile(Path.of(FakeLauncher.arg(launcher.lastCall("export-cms"), "--siblings"))), "an export also gets the title's sibling index");
    }

    @Test
    void controlsAreAppliedAtMediumByDefaultAndOnlyAtHighWhenTheOptionIsOff() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("markup"), "--markup-controls-confidence"));

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{\"markupMedium\":false}"), 202).path("jobId").asText()));
        assertNull(FakeLauncher.arg(launcher.lastCall("markup"), "--markup-controls-confidence"));
        assertNull(FakeLauncher.arg(launcher.lastCall("consolidate"), "--markup-controls-confidence"));
    }

    @Test
    void cancellingDuringTheAssignmentReturnsToTheConfirmedParent() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.blockOn = "judge";
        String job = json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText();
        for (int i = 0; i < 200 && !launcher.subs().contains("judge"); i++) Thread.sleep(20);

        assertEquals(200, post("/api/v1/jobs/" + job + "/cancel", "{}").statusCode());

        assertEquals("CANCELLED", await(job));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-837"));
        assertEquals("Cancelled during assignment", json(get(target(title, "AID-837")), 200).path("dynamic").path("message").asText());
    }

    @Test
    void preparingAgainIsRefusedWhileRulesAreBeingAssigned() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.blockOn = "judge";
        String job = json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText();
        for (int i = 0; i < 200 && !launcher.subs().contains("judge"); i++) Thread.sleep(20);

        assertEquals(409, post("/api/v1/titles/" + title + "/prepare", "{}").statusCode());

        launcher.release.countDown();
        assertEquals("DONE", await(job));
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/prepare", "{}"), 202).path("jobId").asText()));
    }

    @Test
    void confirmedDocumentsAreAssignedOneAfterAnotherAndOthersAreLeftAlone() throws Exception {
        String title = registerAndPrepare();
        assertEquals(404, post("/api/v1/titles/nope/assign-all", "{}").statusCode());
        assertEquals(409, post("/api/v1/titles/" + title + "/assign-all", "{}").statusCode(), "nothing is confirmed yet");
        confirm(title, "AID-837", "AID-841");

        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/assign-all", "{}"), 202).path("jobId").asText()));

        assertEquals("ASSIGNED", stage(title, "AID-837"));
        assertEquals("NEW", stage(title, "AID-841"), "a document without a confirmed source is left alone");
        assertEquals(1, launcher.subs().stream().filter("judge"::equals).count());
        assertEquals(409, post("/api/v1/titles/" + title + "/assign-all", "{}").statusCode(), "an assigned document is replaced only when told so");
        assertTrue(post("/api/v1/titles/" + title + "/assign-all", "{}").body().contains("already assigned"));

        confirm(title, "AID-841", "AID-301");
        launcher.calls.clear();
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/assign-all", "{\"replaceAssigned\":true}"), 202).path("jobId").asText()));
        assertEquals(List.of("purge-runs", "match-rules", "judge", "extend", "suggest", "markup", "consolidate",
                "purge-runs", "match-rules", "judge", "extend", "suggest", "markup", "consolidate"), launcher.subs(), "each document replaces its earlier result in its turn");
        assertEquals("ASSIGNED", stage(title, "AID-841"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("judge"), "--target").endsWith("AID-841_enriched.json"));
    }

    @Test
    void assignAllPassesTheMarkupConfidenceToEveryDocument() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");

        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/assign-all", "{\"markupMedium\":true}"), 202).path("jobId").asText()));

        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("markup"), "--markup-controls-confidence"));
        assertEquals("MEDIUM", FakeLauncher.arg(launcher.lastCall("consolidate"), "--markup-controls-confidence"));
    }

    @Test
    void assigningAgainReplacesTheEarlierResultOfThatDocumentOnly() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));
        Path work = dir.resolve("work/titles/" + title + "/work/AID-837");
        Path old = work.resolve("dynamic/packets/old-run/marker.txt");
        Path oldExport = work.resolve("dynamic/export/old-run/file.html");
        Files.createDirectories(old.getParent());
        Files.writeString(old, "x");
        Files.createDirectories(oldExport.getParent());
        Files.writeString(oldExport, "x");
        Path other = dir.resolve("work/titles/" + title + "/work/AID-841/packets/keep/marker.txt");
        Files.createDirectories(other.getParent());
        Files.writeString(other, "x");

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        assertEquals("studiodyn-" + title + "-AID-837-", FakeLauncher.arg(launcher.lastCall("purge-runs"), "--run-prefix"));
        assertFalse(Files.exists(old.getParent().getParent()), "the earlier packets are gone");
        assertFalse(Files.exists(work.resolve("dynamic/export")), "and the earlier export");
        assertTrue(Files.exists(work.resolve("AID-837.parent-decision.json")), "the confirmed KB source stays");
        assertTrue(Files.exists(other), "another document is untouched");
        assertEquals("ASSIGNED", stage(title, "AID-837"));
        assertTrue(Files.isRegularFile(work.resolve("dynamic/consolidated/" + json(get(target(title, "AID-837")), 200).path("dynamic").path("runId").asText() + "/AID-837.consolidated.json")));
    }

    @Test
    void aFailedPurgeFailsTheAssignmentBeforeAnythingElseRuns() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.exitCodes.put("purge-runs", 1);

        assertEquals("FAILED", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        assertFalse(launcher.subs().contains("match-rules"));
        assertTrue(json(get(target(title, "AID-837")), 200).path("dynamic").path("message").asText().contains("Removing the earlier result failed"));
    }

    @Test
    void aCleanUpRemovesEveryRunAndFolderAndKeepsTheConfirmedSources() throws Exception {
        String title = registerAndPrepare();
        assertEquals(400, post("/api/v1/assignments/cleanup", "{\"confirm\":\"yes\"}").statusCode(), "the word CLEAN is needed");
        confirm(title, "AID-837", "AID-841");
        String assignJob = json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText();
        assertEquals("DONE", await(assignJob));
        Path work = dir.resolve("work/titles/" + title + "/work/AID-837");
        assertTrue(Files.isDirectory(work.resolve("dynamic/consolidated")));

        String job = json(post("/api/v1/assignments/cleanup", "{\"confirm\":\"CLEAN\"}"), 202).path("jobId").asText();

        assertEquals("DONE", await(job));
        List<String> purge = launcher.lastCall("purge-runs");
        assertEquals("studio-", FakeLauncher.arg(purge, "--run-prefix"));
        assertTrue(purge.contains("--vacuum"));
        assertFalse(Files.exists(work.resolve("dynamic")));
        assertFalse(Files.exists(work.resolve("packets")));
        assertTrue(Files.exists(work.resolve("AID-837.parent-decision.json")), "the decision stays");
        JsonNode target = json(get(target(title, "AID-837")), 200);
        assertEquals("PARENT_CONFIRMED", target.path("stage").asText());
        assertTrue(target.path("runId").isNull());
        assertEquals("NEW", stage(title, "AID-841"), "a document without a decision goes back to new");
        assertEquals(404, get("/api/v1/jobs/" + assignJob).statusCode(), "the earlier assignment job is forgotten");
        assertEquals(404, get(target(title, "AID-837") + "/result").statusCode());
    }

    @Test
    void aCleanUpIsRefusedWhileAnActionRuns() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.blockOn = "judge";
        String job = json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText();
        for (int i = 0; i < 200 && !launcher.subs().contains("judge"); i++) Thread.sleep(20);

        assertEquals(409, post("/api/v1/assignments/cleanup", "{\"confirm\":\"CLEAN\"}").statusCode());
        assertFalse(launcher.subs().contains("purge-runs") && launcher.lastCall("purge-runs").contains("--vacuum"));

        launcher.release.countDown();
        assertEquals("DONE", await(job));
    }

    @Test
    void aFailingDocumentDoesNotStopTheAssignmentOfTheOthersAndIsTriedAgainLater() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        confirm(title, "AID-841", "AID-301");
        launcher.exitCodes.put("judge", 1);

        String job = json(post("/api/v1/titles/" + title + "/assign-all", "{}"), 202).path("jobId").asText();

        assertEquals("DONE", await(job));
        assertEquals(2, launcher.subs().stream().filter("judge"::equals).count(), "the second document was still tried");
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-837"), "a failed run gives the stage back");
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-841"));
        assertTrue(json(get(target(title, "AID-837")), 200).path("dynamic").path("message").asText().contains("Judge (LLM pass 1) failed"));

        launcher.exitCodes.remove("judge");
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/assign-all", "{}"), 202).path("jobId").asText()));
        assertEquals("ASSIGNED", stage(title, "AID-837"));
        assertEquals("ASSIGNED", stage(title, "AID-841"));
    }

    @Test
    void cancellingTheAssignmentOfAllDocumentsReturnsTheUnstartedOnesToTheirConfirmedSource() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        confirm(title, "AID-841", "AID-301");
        launcher.blockOn = "judge";
        String job = json(post("/api/v1/titles/" + title + "/assign-all", "{}"), 202).path("jobId").asText();
        for (int i = 0; i < 200 && !launcher.subs().contains("judge"); i++) Thread.sleep(20);

        JsonNode waiting = json(get(target(title, "AID-841")), 200);
        assertEquals("ASSIGNING", waiting.path("stage").asText());
        assertEquals("Waiting for its turn", waiting.path("message").asText());
        assertEquals(409, post(target(title, "AID-841") + "/assign", "{}").statusCode(), "a waiting document is busy");

        assertEquals(200, post("/api/v1/jobs/" + job + "/cancel", "{}").statusCode());

        assertEquals("CANCELLED", await(job));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-837"));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-841"));
        assertTrue(json(get(target(title, "AID-841")), 200).path("dynamic").isNull(), "the unstarted document has no run record");
        assertEquals(1, launcher.subs().stream().filter("judge"::equals).count(), "the second document never started");
    }

    @Test
    void trustingTheSystemRanksAndConfirmsTheTopSourceUnderTheGivenName() throws Exception {
        String title = registerAndPrepare();

        assertEquals(400, post(target(title, "AID-837") + "/rank-parents", "{\"trust\":true}").statusCode(), "a name is needed");
        assertEquals(0, launcher.subs().stream().filter("select-parent"::equals).count());

        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/rank-parents", "{\"trust\":true,\"analyst\":\"ann\"}"), 202).path("jobId").asText()));

        List<String> call = launcher.lastCall("select-parent");
        assertTrue(call.contains("--confirm-top"));
        assertEquals("ann", FakeLauncher.arg(call, "--analyst"));
        assertTrue(FakeLauncher.arg(call, "--rationale").contains("I trust the system"));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-837"));
        assertEquals("NEW", stage(title, "AID-841"), "only the asked document is ranked");

        assertEquals("DONE", await(json(post(target(title, "AID-841") + "/rank-parents", "{}"), 202).path("jobId").asText()));
        assertFalse(launcher.lastCall("select-parent").contains("--confirm-top"), "without the box a ranking only recommends");
        assertEquals("PARENT_RANKED", stage(title, "AID-841"));
    }

    @Test
    void thePackageIsRankedInOneJobAndOnlyDocumentsWithoutADecisionAreTouched() throws Exception {
        String title = registerAndPrepare();
        assertEquals(404, post("/api/v1/titles/nope/rank-all", "{}").statusCode());
        confirm(title, "AID-841", "AID-301");

        String job = json(post("/api/v1/titles/" + title + "/rank-all", "{}"), 202).path("jobId").asText();
        assertEquals("DONE", await(job));

        assertEquals(1, batches(), "one assigner process for the whole package");
        JsonNode asked = MAPPER.readTree(Path.of(FakeLauncher.arg(launcher.lastCall("select-parents"), "--targets")).toFile());
        assertEquals(1, asked.size(), "one document had no decision");
        assertTrue(asked.get(0).path("target").asText().endsWith("AID-837_enriched.json"));
        assertEquals("PARENT_RANKED", stage(title, "AID-837"));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-841"), "a confirmed parent is left as it is");
        assertEquals(409, post("/api/v1/titles/" + title + "/rank-all", "{}").statusCode(), "already ranked documents are not ranked again");

        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/rank-all", "{\"trust\":true,\"analyst\":\"ann\"}"), 202).path("jobId").asText()));
        assertTrue(launcher.lastCall("select-parents").contains("--confirm-top"));
        assertEquals("ann", FakeLauncher.arg(launcher.lastCall("select-parents"), "--analyst"));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-837"));
        assertEquals(409, post("/api/v1/titles/" + title + "/rank-all", "{}").statusCode(), "nothing is left to rank");
    }

    @Test
    void rankingAgainReplacesConfirmedDecisionsButNotAssignedDocuments() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-841", "AID-301");
        confirm(title, "AID-837", "AID-301");
        assertEquals("DONE", await(json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText()));

        assertEquals(409, post("/api/v1/titles/" + title + "/rank-all", "{}").statusCode(), "without again, confirmed documents are left");
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/rank-all", "{\"again\":true}"), 202).path("jobId").asText()));

        JsonNode asked = MAPPER.readTree(Path.of(FakeLauncher.arg(launcher.lastCall("select-parents"), "--targets")).toFile());
        assertEquals(1, asked.size(), "the assigned document is not ranked again");
        assertTrue(asked.get(0).path("target").asText().endsWith("AID-841_enriched.json"));
        assertFalse(launcher.lastCall("select-parents").contains("--confirm-top"));
        assertEquals("PARENT_RANKED", stage(title, "AID-841"));
        assertEquals("ASSIGNED", stage(title, "AID-837"));

        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/rank-all", "{\"again\":true,\"trust\":true,\"analyst\":\"ann\"}"), 202).path("jobId").asText()));
        assertTrue(launcher.lastCall("select-parents").contains("--confirm-top"));
        assertEquals("PARENT_CONFIRMED", stage(title, "AID-841"));
    }

    private long batches() {
        return launcher.subs().stream().filter("select-parents"::equals).count();
    }

    @Test
    void aFailingDocumentDoesNotStopTheBatchAndAFailingToolFailsIt() throws Exception {
        String title = registerAndPrepare();
        launcher.failDocs.add("AID-837");

        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/rank-all", "{}"), 202).path("jobId").asText()));

        assertEquals("FAILED", stage(title, "AID-837"));
        assertTrue(json(get(target(title, "AID-837")), 200).path("message").asText().contains("Cannot read the target of AID-837"));
        assertEquals("PARENT_RANKED", stage(title, "AID-841"));
        assertEquals(1, batches(), "both documents went through one process");

        launcher.failDocs.clear();
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/rank-all", "{}"), 202).path("jobId").asText()));
        assertEquals("PARENT_RANKED", stage(title, "AID-837"), "a failed document is ranked again");

        launcher.exitCodes.put("select-parents", 2);
        String job = json(post("/api/v1/titles/" + title + "/rank-all", "{\"trust\":true,\"analyst\":\"ann\"}"), 202).path("jobId").asText();
        assertEquals("FAILED", await(job));
        assertEquals("FAILED", stage(title, "AID-837"));
        assertEquals("FAILED", stage(title, "AID-841"));
        assertTrue(json(get(target(title, "AID-841")), 200).path("message").asText().contains("exit code 2"));
    }

    @Test
    void aTitleIsRemovedWithItsWorkFolderAndNeverItsSource() throws Exception {
        String title = registerAndPrepare();
        Path work = dir.resolve("work/titles/" + title);
        assertEquals(work.toString(), json(get("/api/v1/titles/" + title), 200).path("workFolder").asText());
        assertTrue(Files.isDirectory(work));

        assertEquals(0, json(delete("/api/v1/titles/" + title, "{}"), 200).path("documentsWithResults").asInt());

        assertFalse(Files.exists(work), "the work folder is gone");
        assertEquals(404, get("/api/v1/titles/" + title).statusCode());
        assertEquals(0, json(get("/api/v1/titles"), 200).path("titles").size());
        assertEquals("x", Files.readString(source.resolve("Html/100 Folder/AID-837 Var Int Entities.html")), "the source folder is untouched");
        assertEquals(404, delete("/api/v1/titles/" + title, "{}").statusCode());
        assertEquals(404, delete("/api/v1/titles/..%2Fwork", "{}").statusCode());
    }

    @Test
    void aTitleWithResultsNeedsItsIdToBeRemoved() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");

        assertEquals(400, delete("/api/v1/titles/" + title, "{}").statusCode());
        assertEquals(400, delete("/api/v1/titles/" + title, "{\"confirm\":\"other\"}").statusCode());
        assertEquals(200, get("/api/v1/titles/" + title).statusCode());

        assertEquals(1, json(delete("/api/v1/titles/" + title, "{\"confirm\":\"" + title + "\"}"), 200).path("documentsWithResults").asInt());
        assertEquals(404, get("/api/v1/titles/" + title).statusCode());
    }

    @Test
    void aTitleIsNotRemovedWhileRulesAreBeingAssigned() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        launcher.blockOn = "judge";
        String job = json(post(target(title, "AID-837") + "/assign", "{}"), 202).path("jobId").asText();
        for (int i = 0; i < 200 && !launcher.subs().contains("judge"); i++) Thread.sleep(20);

        assertEquals(409, delete("/api/v1/titles/" + title, "{\"confirm\":\"" + title + "\"}").statusCode());
        assertTrue(Files.isDirectory(dir.resolve("work/titles/" + title)));

        launcher.release.countDown();
        assertEquals("DONE", await(job));
    }

    @Test
    void workCutOffByAStopIsMarkedFailedAtTheNextStart() throws Exception {
        String title = registerAndPrepare();
        confirm(title, "AID-837", "AID-841");
        server.close();
        StudioDatabase database = StudioDatabase.open(config.workDir().resolve("studio.db"));
        TitleStore store = new TitleStore(database, MAPPER);
        store.setStage(title, "AID-837", "ASSIGNING", "Judge");
        store.createTitle("half", "Half", source.toString());

        server = StudioServer.start(config, Map.of(), launcher);

        assertEquals("FAILED", stage(title, "AID-837"));
        assertEquals("FAILED", json(get("/api/v1/titles/half"), 200).path("status").asText());
    }
}
