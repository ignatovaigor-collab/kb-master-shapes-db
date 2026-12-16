package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.studio.StudioConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Assignment runs: every run uses the active instructions, keeps its result in its own folder and refuses the removed Static mode. */
class InstructionRunTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final FakeLauncher launcher = new FakeLauncher();
    private Path dir;
    private StudioConfig config;
    private StudioServer server;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception {
        dir = temp;
        config = InstructionSnapshotTest.config(temp);
        Path processor = temp.resolve("processor");
        touch(processor.resolve("JavaCode/target/kb-input-package-processor.jar"));
        touch(temp.resolve("assigner/KB_Config/parent_ranking.json"));
        Files.writeString(temp.resolve("azure.config"), "endpoint=https://example.openai.azure.com\napiKey=SECRET-KEY-123\n");
        Path source = temp.resolve("package");
        touch(source.resolve("Html/100 Folder/AID-837 Var Int Entities.html"));
        touch(source.resolve("Html/100 Folder/AID-841 Other form.html"));
        server = StudioServer.start(config, Map.of(), launcher, path -> { });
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

    private static String target(String title, String code) {
        return "/api/v1/titles/" + title + "/targets/" + code;
    }

    private JsonNode targetJson(String title, String code) throws Exception {
        return json(get(target(title, code)), 200);
    }

    /** A prepared title whose AID-837 has a confirmed KB source. */
    private String preparedAndConfirmed() throws Exception {
        String source = MAPPER.writeValueAsString(dir.resolve("package").toString());
        JsonNode created = json(post("/api/v1/titles", "{\"name\":\"2025 CIRA\",\"sourcePath\":" + source + "}"), 202);
        assertEquals("DONE", await(created.path("jobId").asText()));
        String title = created.path("titleId").asText();
        String job = json(post(target(title, "AID-837") + "/parent", "{\"confirm\":\"AID-841\",\"analyst\":\"ann\",\"rationale\":\"same form\"}"), 202).path("jobId").asText();
        assertEquals("DONE", await(job));
        return title;
    }

    /** Imports the built-in prompts and makes version 1 of the cards R1 and R2 active. */
    private void prepareInstructions() throws Exception {
        json(post("/api/v1/instructions/import", "{\"author\":\"ann\"}"), 200);
        for (String[] card : new String[][] {{"R1", InstructionSnapshotTest.BLOCK_1}, {"R2", InstructionSnapshotTest.BLOCK_2}}) {
            String body = "{\"author\":\"ann\",\"reason\":\"first\",\"activate\":true,\"body\":" + MAPPER.writeValueAsString(card[1]) + "}";
            json(post("/api/v1/instructions/cards/" + card[0] + "/versions", body), 201);
        }
    }

    private String assign(String title, String code, String body) throws Exception {
        return await(json(post(target(title, code) + "/assign", body), 202).path("jobId").asText());
    }

    private static List<String> callsWith(FakeLauncher launcher, String sub) {
        return launcher.calls.stream().filter(c -> FakeLauncher.sub(c).equals(sub)).map(Object::toString).toList();
    }

    @Test
    void aRunUsesTheSnapshotOfTheActiveInstructionsAndKeepsItsResultInTheDynamicFolder() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        Path work = dir.resolve("work/titles/" + title + "/work/AID-837");

        assertEquals("DONE", assign(title, "AID-837", "{}"));

        List<String> judge = launcher.lastCall("judge");
        assertTrue(FakeLauncher.arg(judge, "--prompt-file").endsWith("prompt_placement.md"));
        assertTrue(FakeLauncher.arg(judge, "--prompt-version").startsWith("dyn-"));
        assertTrue(FakeLauncher.arg(judge, "--rule-cards").endsWith("rule_cards.md"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("extend"), "--prompt-file").endsWith("prompt_extension.md"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("suggest"), "--prompt-file").endsWith("prompt_suggestion.md"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("markup"), "--prompt-file").endsWith("prompt_markup.md"));
        assertEquals(FakeLauncher.arg(judge, "--prompt-version"), FakeLauncher.arg(launcher.lastCall("markup"), "--prompt-version"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("suggest"), "--rule-cards").endsWith("rule_cards.md"));
        assertEquals(work.resolve("dynamic/consolidated").toString(), FakeLauncher.arg(launcher.lastCall("consolidate"), "--out-dir"));
        assertEquals("studiodyn-" + title + "-AID-837-", FakeLauncher.arg(launcher.lastCall("purge-runs"), "--run-prefix"));

        JsonNode after = targetJson(title, "AID-837");
        assertEquals("ASSIGNED", after.path("stage").asText());
        assertTrue(after.path("runId").isNull(), "no legacy Static run is made");
        assertTrue(after.path("dynamic").path("runId").asText().startsWith("studiodyn-" + title + "-AID-837-"));
        assertEquals("ASSIGNED", after.path("dynamic").path("state").asText());
        assertTrue(Files.isRegularFile(work.resolve("dynamic/consolidated/" + after.path("dynamic").path("runId").asText() + "/AID-837.consolidated.json")));

        assertEquals(200, get(target(title, "AID-837") + "/result").statusCode());
        assertEquals(200, get(target(title, "AID-837") + "/result?mode=dynamic").statusCode());
        assertEquals(404, get(target(title, "AID-837") + "/result?mode=static").statusCode(), "there is no legacy result");
        assertTrue(json(get(target(title, "AID-837") + "/files"), 200).path("result").path("path").asText().contains("dynamic"));
        assertEquals(400, get(target(title, "AID-837") + "/result?mode=other").statusCode());
    }

    @Test
    void pass3IsOfferedTheRarelyUsedRuleTypesOnlyWhenAsked() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();

        assertEquals("DONE", assign(title, "AID-837", "{}"));
        assertFalse(launcher.lastCall("suggest").contains("--offer-gated"), "off by default");

        assertEquals("DONE", assign(title, "AID-837", "{\"offerGated\":true}"));
        assertTrue(launcher.lastCall("suggest").contains("--offer-gated"));
        for (String sub : List.of("match-rules", "judge", "extend", "consolidate")) {
            assertFalse(launcher.lastCall(sub).contains("--offer-gated"), sub + " has no such option");
        }

        String job = json(post("/api/v1/titles/" + title + "/assign-all", "{\"offerGated\":true,\"replaceAssigned\":true}"), 202).path("jobId").asText();
        assertEquals("DONE", await(job));
        assertTrue(launcher.lastCall("suggest").contains("--offer-gated"), "the package run passes it on too");

        assertEquals("DONE", assign(title, "AID-837", "{\"offerGated\":false}"));
        assertFalse(launcher.lastCall("suggest").contains("--offer-gated"));
    }

    @Test
    void aRunNeedsTheInstructionsToBeImportedAndAtLeastOneActiveCard() throws Exception {
        String title = preparedAndConfirmed();

        assertEquals(409, post(target(title, "AID-837") + "/assign", "{}").statusCode(), "nothing is imported yet");
        json(post("/api/v1/instructions/import", "{\"author\":\"ann\"}"), 200);
        assertEquals(409, post(target(title, "AID-837") + "/assign", "{}").statusCode(), "no card is active yet");
        assertEquals("PARENT_CONFIRMED", targetJson(title, "AID-837").path("stage").asText(), "a refused run changes nothing");
        assertFalse(launcher.subs().contains("judge"));
    }

    @Test
    void theRemovedStaticModeAndUnknownModesAreRefused() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();

        assertEquals(400, post(target(title, "AID-837") + "/assign", "{\"mode\":\"static\"}").statusCode());
        assertTrue(post(target(title, "AID-837") + "/assign", "{\"mode\":\"static\"}").body().contains("Static mode was removed"));
        assertEquals(400, post(target(title, "AID-837") + "/assign", "{\"mode\":\"fancy\"}").statusCode());
        assertEquals(400, post("/api/v1/titles/" + title + "/assign-all", "{\"mode\":\"static\"}").statusCode());
        assertEquals("DONE", assign(title, "AID-837", "{\"mode\":\"dynamic\"}"), "the old explicit value still works");
        assertEquals("ASSIGNED", targetJson(title, "AID-837").path("stage").asText());
    }

    @Test
    void aFailedRunIsRecordedAndCannotBeExported() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        launcher.exitCodes.put("judge", 1);

        assertEquals("FAILED", assign(title, "AID-837", "{}"));

        JsonNode after = targetJson(title, "AID-837");
        assertEquals("PARENT_CONFIRMED", after.path("stage").asText(), "the stage is what it was before the run");
        assertEquals("FAILED", after.path("dynamic").path("state").asText());
        assertTrue(after.path("dynamic").path("message").asText().contains("Judge"));
        assertEquals(409, post(target(title, "AID-837") + "/export", "{}").statusCode(), "a failed run cannot be exported");
    }

    @Test
    void aFailedRerunLeavesTheDocumentWithoutAResultAndNotAssigned() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        assertEquals("DONE", assign(title, "AID-837", "{}"));
        launcher.exitCodes.put("judge", 1);

        assertEquals("FAILED", assign(title, "AID-837", "{}"));

        JsonNode after = targetJson(title, "AID-837");
        assertEquals("PARENT_CONFIRMED", after.path("stage").asText(), "the earlier result was deleted when the run started");
        assertEquals("FAILED", after.path("dynamic").path("state").asText());
        assertEquals(404, get(target(title, "AID-837") + "/result").statusCode());
    }

    @Test
    void theChosenExamplesGoIntoTheRuleCardsOfTheRunOnly() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        String edit = "{\"author\":\"ann\",\"reason\":\"examples\",\"activate\":true,\"body\":" + MAPPER.writeValueAsString(InstructionSnapshotTest.BLOCK_1)
                + ",\"examples\":\"EXAMPLES\\nExample 1\\n  Situation: a\"}";
        json(post("/api/v1/instructions/cards/R1/versions", edit), 201);

        assertEquals("DONE", assign(title, "AID-837", "{}"));
        String without = Files.readString(Path.of(FakeLauncher.arg(launcher.lastCall("judge"), "--rule-cards")), StandardCharsets.UTF_8);
        assertEquals("DONE", assign(title, "AID-837", "{\"examples\":[\"R1\"]}"));
        String with = Files.readString(Path.of(FakeLauncher.arg(launcher.lastCall("judge"), "--rule-cards")), StandardCharsets.UTF_8);

        assertFalse(without.contains("Situation: a"));
        assertTrue(with.contains("Situation: a"));
        assertEquals(400, post(target(title, "AID-837") + "/assign", "{\"examples\":\"R1\"}").statusCode());
        long snapshotId = targetJson(title, "AID-837").path("dynamic").path("snapshotId").asLong();
        assertEquals("R1", json(get("/api/v1/instructions/snapshots/" + snapshotId), 200).path("examplesIncluded").get(0).asText());
    }

    @Test
    void assigningAllSkipsWhatIsAlreadyAssignedUnlessItIsToBeReplaced() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        assertEquals("DONE", assign(title, "AID-837", "{}"));

        assertEquals(409, post("/api/v1/titles/" + title + "/assign-all", "{}").statusCode());
        assertTrue(post("/api/v1/titles/" + title + "/assign-all", "{}").body().contains("already assigned"));
        assertEquals("DONE", await(json(post("/api/v1/titles/" + title + "/assign-all", "{\"replaceAssigned\":true}"), 202).path("jobId").asText()));
        assertEquals(2, callsWith(launcher, "judge").stream().filter(c -> c.contains("--prompt-file")).count());
    }

    @Test
    void aCleanUpRemovesTheRunsAndFoldersOfBothSlots() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        assertEquals("DONE", assign(title, "AID-837", "{}"));
        Path work = dir.resolve("work/titles/" + title + "/work/AID-837");
        assertTrue(Files.isDirectory(work.resolve("dynamic")));

        assertEquals("DONE", await(json(post("/api/v1/assignments/cleanup", "{\"confirm\":\"CLEAN\"}"), 202).path("jobId").asText()));

        List<String> prefixes = launcher.calls.stream().filter(c -> FakeLauncher.sub(c).equals("purge-runs")).map(c -> FakeLauncher.arg(c, "--run-prefix")).toList();
        assertTrue(prefixes.contains("studiodyn-") && prefixes.contains("studio-"), prefixes.toString());
        assertFalse(Files.exists(work.resolve("dynamic")));
        JsonNode after = targetJson(title, "AID-837");
        assertTrue(after.path("dynamic").isNull());
        assertTrue(after.path("runId").isNull());
        assertEquals(404, get(target(title, "AID-837") + "/result").statusCode());
    }

    @Test
    void anExportIsMadeFromTheRun() throws Exception {
        String title = preparedAndConfirmed();
        prepareInstructions();
        assertEquals(409, post(target(title, "AID-837") + "/export", "{}").statusCode(), "nothing is assigned yet");
        Files.createDirectories(dir.resolve("package/Html"));
        assertEquals("DONE", assign(title, "AID-837", "{}"));

        assertEquals(200, post(target(title, "AID-837") + "/export", "{}").statusCode());

        String runId = targetJson(title, "AID-837").path("dynamic").path("runId").asText();
        assertEquals(runId, FakeLauncher.arg(launcher.lastCall("export-cms"), "--run-id"));
        assertTrue(FakeLauncher.arg(launcher.lastCall("export-cms"), "--out-dir").endsWith("dynamic" + java.io.File.separator + "export"));
        assertEquals(200, get(target(title, "AID-837") + "/export/file").statusCode());
        assertEquals(404, get(target(title, "AID-837") + "/export/file?mode=static").statusCode(), "nothing was exported for a legacy run");
        assertEquals(409, post(target(title, "AID-837") + "/export", "{\"mode\":\"static\"}").statusCode(), "there is no legacy run to export");
    }
}
