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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbFlowTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final FakeKbLauncher launcher = new FakeKbLauncher();
    private Path dir;
    private Path source;
    private Path shapes;
    private Path processor;
    private StudioConfig config;
    private StudioServer server;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception {
        dir = temp;
        shapes = temp.resolve("shapes");
        processor = temp.resolve("processor");
        touch(shapes.resolve("JavaCode/target/kb-master-shapes-creator.jar"));
        touch(shapes.resolve("KB_Config/routing.json"));
        touch(processor.resolve("JavaCode/target/kb-input-package-processor.jar"));
        touch(processor.resolve("KB_InputPackages/Shipped_input/Html/s.html"));
        touch(temp.resolve("assigner/KB_Rules_Assigner_App/target/kb-rules-assigner.jar"));
        touch(temp.resolve("assigner/KB_Config/catalogs/Rule_Catalog.json"));
        FakeKbLauncher.database(temp.resolve("startup.db"), "b-startup");
        source = temp.resolve("package");
        touch(source.resolve("Html/100 Folder/AID-1.html"));
        touch(source.resolve("Word/AID-1.docx"));
        config = new StudioConfig(0, temp.resolve("startup.db"), temp.resolve("runs.db"), temp.resolve("work"), temp.resolve("azure.config"), 2,
                temp.resolve("assigner"), processor, shapes);
        server = StudioServer.start(config, Map.of(), launcher);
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

    private HttpResponse<String> send(String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path));
        if (method.equals("GET")) builder.GET();
        else {
            builder.header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + server.port())
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private String await(String jobId) throws Exception {
        for (int i = 0; i < 400; i++) {
            String status = json(send("GET", "/api/v1/jobs/" + jobId, null), 200).path("status").asText();
            if (!status.equals("QUEUED") && !status.equals("RUNNING")) return status;
            Thread.sleep(25);
        }
        throw new AssertionError("Job " + jobId + " did not finish");
    }

    private void addPackage() throws Exception {
        json(send("POST", "/api/v1/kb/packages", "{\"name\":\"Pkg\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}"), 201);
    }

    private JsonNode pipeline(String id) throws Exception {
        return json(send("GET", "/api/v1/kb/pipelines/" + id, null), 200);
    }

    /** Adds a package, builds, and returns the pipeline id after the build steps are done. */
    private String built() throws Exception {
        addPackage();
        JsonNode created = json(send("POST", "/api/v1/kb/pipelines", "{\"label\":\"first\"}"), 202);
        assertEquals("DONE", await(created.path("jobId").asText()));
        return created.path("pipelineId").asText();
    }

    private static String approval(String reviewer) {
        return "{\"reviewer\":\"" + reviewer + "\",\"reviewOnlyDisposition\":\"two review-only bundles read\",\"conflictSampleDisposition\":\"sample read\"}";
    }

    private long fileCount(Path folder) throws Exception {
        try (Stream<Path> walk = Files.walk(folder)) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void packagesAreCopiedListedAndRemoved() throws Exception {
        JsonNode before = json(send("GET", "/api/v1/kb/packages", null), 200);
        assertEquals(0, before.path("packages").size());
        assertEquals("Shipped", before.path("sources").get(0).path("name").asText());
        assertFalse(before.path("sources").get(0).path("added").asBoolean());

        addPackage();

        JsonNode after = json(send("GET", "/api/v1/kb/packages", null), 200);
        assertEquals("Pkg", after.path("packages").get(0).path("name").asText());
        assertEquals(2, after.path("packages").get(0).path("files").asInt());
        assertTrue(Files.exists(dir.resolve("work/kb/proc/KB_InputPackages/Pkg_input/Html/100 Folder/AID-1.html")));
        assertTrue(Files.exists(source.resolve("Word/AID-1.docx")), "the source folder is only read");
        assertEquals(409, send("POST", "/api/v1/kb/packages", "{\"name\":\"Pkg\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}").statusCode());
        assertEquals(400, send("POST", "/api/v1/kb/packages", "{\"name\":\"../x\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}").statusCode());
        assertEquals(400, send("POST", "/api/v1/kb/packages", "{\"name\":\"NoHtml\",\"sourcePath\":" + MAPPER.writeValueAsString(dir.resolve("assigner").toString()) + "}").statusCode());
        assertEquals(400, send("POST", "/api/v1/kb/packages", "{\"name\":\"Rel\",\"sourcePath\":\"relative/path\"}").statusCode());

        json(send("DELETE", "/api/v1/kb/packages/Pkg", "{}"), 200);
        assertEquals(0, json(send("GET", "/api/v1/kb/packages", null), 200).path("packages").size());
        assertEquals(404, send("DELETE", "/api/v1/kb/packages/Pkg", "{}").statusCode());
    }

    @Test
    void aBuildNeedsPackagesAndTheJars() throws Exception {
        assertEquals(409, send("POST", "/api/v1/kb/pipelines", "{}").statusCode());
        Files.delete(shapes.resolve("JavaCode/target/kb-master-shapes-creator.jar"));
        addPackage();
        assertEquals(409, send("POST", "/api/v1/kb/pipelines", "{}").statusCode());
        assertEquals(0, json(send("GET", "/api/v1/kb/pipelines", null), 200).path("pipelines").size(), "no record is left behind");
    }

    @Test
    void aBuildNeedsTheRuleCatalog() throws Exception {
        Files.delete(dir.resolve("assigner/KB_Config/catalogs/Rule_Catalog.json"));
        addPackage();
        assertEquals(409, send("POST", "/api/v1/kb/pipelines", "{}").statusCode());
        assertEquals(0, json(send("GET", "/api/v1/kb/pipelines", null), 200).path("pipelines").size(), "no record is left behind");
        assertTrue(launcher.calls.isEmpty());
    }

    @Test
    void aBuildRunsTheStepsInOrderInTheStudiosOwnFolders() throws Exception {
        long shapesFiles = fileCount(shapes);
        long processorFiles = fileCount(processor);

        String id = built();

        assertEquals(List.of("processor:all", "shapes:all", "shapes:all", "shapes:verify", "shapes:validate"), launcher.keys());
        JsonNode p = pipeline(id);
        assertEquals("VALIDATED", p.path("state").asText());
        assertEquals("approve", p.path("next").asText());
        assertEquals("first", p.path("label").asText());
        assertEquals("Pkg", p.path("packages").get(0).asText());
        for (String step : List.of("PROCESS", "SHAPES", "REBUILD", "VERIFY", "VALIDATE")) assertEquals("DONE", p.path("steps").path(step).path("status").asText(), step);
        assertEquals(2, p.path("evidence").path("process").path("documents").asInt());
        assertEquals("DETERMINISTIC_REBUILD_MATCH", p.path("evidence").path("verify").path("status").asText());
        assertEquals(1, p.path("evidence").path("validate").path("transferBundles").asInt());
        assertEquals(FakeKbLauncher.BUNDLE, p.path("bundleKeys").get(0).asText());
        assertEquals("VALIDATING", p.path("database").path("builds").get(0).path("status").asText());
        assertEquals(java.util.Set.of("completeness", "publication"), java.util.Set.of(p.path("reports").get(0).asText(), p.path("reports").get(1).asText()));

        List<String> shapesCall = launcher.calls.get(1);
        assertEquals(shapes.toAbsolutePath().normalize().toString(), FakeKbLauncher.arg(shapesCall, "--root"));
        assertTrue(FakeKbLauncher.arg(shapesCall, "--work").startsWith(dir.resolve("work").toString()));
        assertTrue(launcher.calls.get(2).contains(dir.resolve("work/kb/pipelines/" + id + "/rebuild").toString()));
        assertEquals(id, FakeKbLauncher.arg(launcher.calls.get(0), "--build-id"));
        String catalog = dir.resolve("assigner/KB_Config/catalogs/Rule_Catalog.json").toString();
        for (int call : List.of(0, 1, 2)) assertEquals(catalog, FakeKbLauncher.arg(launcher.calls.get(call), "--catalog"), "the processor and both shapes runs use the assigner's catalog");
        assertEquals(shapesFiles, fileCount(shapes), "nothing is written into the shapes module");
        assertEquals(processorFiles, fileCount(processor), "nothing is written into the processor module");
        assertEquals("Publication validation", json(send("GET", "/api/v1/kb/pipelines/" + id + "/reports/publication", null), 200).path("text").asText().lines().findFirst().get().substring(2));
        assertEquals(404, send("GET", "/api/v1/kb/pipelines/" + id + "/reports/other", null).statusCode());
    }

    @Test
    void aFailedStepIsContinuedFromThatStep() throws Exception {
        launcher.exitCodes.put("shapes:verify", 1);
        addPackage();
        JsonNode created = json(send("POST", "/api/v1/kb/pipelines", "{}"), 202);
        String id = created.path("pipelineId").asText();
        assertEquals("FAILED", await(created.path("jobId").asText()));

        JsonNode failed = pipeline(id);
        assertEquals("FAILED", failed.path("state").asText());
        assertEquals("VERIFY", failed.path("failedStep").asText());
        assertEquals("run", failed.path("next").asText());
        assertEquals("DONE", failed.path("steps").path("REBUILD").path("status").asText());
        assertTrue(failed.path("steps").path("VERIFY").path("message").asText().contains("exit code 1"));

        launcher.exitCodes.clear();
        launcher.calls.clear();
        assertEquals("DONE", await(json(send("POST", "/api/v1/kb/pipelines/" + id + "/run", "{}"), 202).path("jobId").asText()));

        assertEquals(List.of("shapes:verify", "shapes:validate"), launcher.keys());
        assertEquals("VALIDATED", pipeline(id).path("state").asText());
        assertEquals(409, send("POST", "/api/v1/kb/pipelines/" + id + "/run", "{}").statusCode(), "nothing left to run");
    }

    @Test
    void aStepFailsWhenItsResultFileSaysSo() throws Exception {
        launcher.verifyStatus = "DETERMINISTIC_REBUILD_MISMATCH";
        addPackage();
        JsonNode created = json(send("POST", "/api/v1/kb/pipelines", "{}"), 202);
        assertEquals("FAILED", await(created.path("jobId").asText()));

        JsonNode p = pipeline(created.path("pipelineId").asText());
        assertEquals("VERIFY", p.path("failedStep").asText());
        assertTrue(p.path("steps").path("VERIFY").path("message").asText().contains("not the same"));
    }

    @Test
    void anApprovalIsRecordedCheckedAndPublished() throws Exception {
        String id = built();
        String base = "/api/v1/kb/pipelines/" + id;

        assertEquals(400, send("POST", base + "/approve", "{\"reviewer\":\"ann\"}").statusCode(), "dispositions are required");
        assertEquals(409, send("POST", base + "/publish", "{\"confirm\":\"" + id + "\"}").statusCode(), "not checked yet");
        assertEquals("DONE", await(json(send("POST", base + "/approve", approval("Ann")), 202).path("jobId").asText()));

        JsonNode file = MAPPER.readTree(dir.resolve("work/kb/pipelines/" + id + "/approval/approval.json").toFile());
        assertEquals("APPROVED", file.path("decision").asText());
        assertEquals("Ann", file.path("reviewer").asText());
        assertEquals(FakeKbLauncher.BUNDLE, file.path("approvedBundleKeys").get(0).asText());
        assertFalse(file.path("reviewedAt").asText().isEmpty());
        JsonNode ready = pipeline(id);
        assertEquals("READY", ready.path("state").asText());
        assertEquals("publish", ready.path("next").asText());

        assertEquals(400, send("POST", base + "/publish", "{\"confirm\":\"wrong\"}").statusCode());
        assertEquals("DONE", await(json(send("POST", base + "/publish", "{\"confirm\":\"" + id + "\"}"), 202).path("jobId").asText()));

        JsonNode published = pipeline(id);
        assertEquals("PUBLISHED", published.path("state").asText());
        assertEquals("PUBLISHED", published.path("database").path("builds").get(0).path("status").asText());
        assertTrue(published.path("database").path("builds").get(0).path("active").asBoolean());
        assertTrue(launcher.keys().contains("publisher"));
        assertTrue(launcher.calls.get(launcher.calls.size() - 1).contains("--publish"));
        assertEquals(409, send("POST", base + "/publish", "{\"confirm\":\"" + id + "\"}").statusCode());
        assertEquals(409, send("POST", base + "/approve", approval("Ann")).statusCode());
    }

    @Test
    void aPublicationThatCommittedBeforeFailingCountsAsPublished() throws Exception {
        String id = built();
        String base = "/api/v1/kb/pipelines/" + id;
        assertEquals("DONE", await(json(send("POST", base + "/approve", approval("Ann")), 202).path("jobId").asText()));
        launcher.failAfterPublish = true;

        assertEquals("DONE", await(json(send("POST", base + "/publish", "{\"confirm\":\"" + id + "\"}"), 202).path("jobId").asText()));

        JsonNode p = pipeline(id);
        assertEquals("PUBLISHED", p.path("state").asText());
        assertTrue(p.path("steps").path("PUBLISH").path("message").asText().contains("Published, but"));
    }

    @Test
    void aBuildThatIsNotReadyCannotBePublished() throws Exception {
        String id = built();
        launcher.publishable = "false";

        String job = json(send("POST", "/api/v1/kb/pipelines/" + id + "/approve", approval("Ann")), 202).path("jobId").asText();

        assertEquals("FAILED", await(job));
        JsonNode p = pipeline(id);
        assertEquals("FAILED", p.path("state").asText());
        assertEquals("CHECK", p.path("failedStep").asText());
        assertEquals("approve", p.path("next").asText());
        assertTrue(p.path("steps").path("CHECK").path("message").asText().contains("NOT READY"));
        assertEquals(409, send("POST", "/api/v1/kb/pipelines/" + id + "/publish", "{\"confirm\":\"" + id + "\"}").statusCode());
    }

    @Test
    void oneKnowledgeBaseJobRunsAtATimeAndCanBeCancelled() throws Exception {
        launcher.blockOn = "shapes:all";
        addPackage();
        JsonNode created = json(send("POST", "/api/v1/kb/pipelines", "{}"), 202);
        String id = created.path("pipelineId").asText();
        for (int i = 0; i < 200 && !launcher.keys().contains("shapes:all"); i++) Thread.sleep(25);

        assertEquals("RUNNING", pipeline(id).path("state").asText());
        assertEquals(created.path("jobId").asText(), pipeline(id).path("jobId").asText());
        assertEquals(409, send("POST", "/api/v1/kb/pipelines", "{}").statusCode());
        assertEquals(409, send("POST", "/api/v1/kb/packages", "{\"name\":\"Other\",\"sourcePath\":" + MAPPER.writeValueAsString(source.toString()) + "}").statusCode());
        assertEquals(409, send("DELETE", "/api/v1/kb/pipelines/" + id, "{}").statusCode());

        send("POST", "/api/v1/jobs/" + created.path("jobId").asText() + "/cancel", "{}");
        assertEquals("CANCELLED", await(created.path("jobId").asText()));

        JsonNode p = pipeline(id);
        assertEquals("FAILED", p.path("state").asText());
        assertEquals("SHAPES", p.path("failedStep").asText());
        assertEquals("Cancelled", p.path("steps").path("SHAPES").path("message").asText());
        launcher.blockOn = null;
        launcher.calls.clear();
        assertEquals("DONE", await(json(send("POST", "/api/v1/kb/pipelines/" + id + "/run", "{}"), 202).path("jobId").asText()));
        assertEquals("shapes:all", launcher.keys().get(0), "the step starts again, in a cleared folder");
    }

    @Test
    void theAssignWorkspaceCanUseAPipelinesDatabase() throws Exception {
        String id = built();
        assertTrue(json(send("GET", "/api/v1/kb/pipelines", null), 200).path("pipelines").get(0).path("selectable").asBoolean(), "a validated build is offered in the dropdown");
        assertEquals("startup", json(send("GET", "/api/v1/config", null), 200).path("kbSource").asText());
        assertEquals("b-startup", json(send("GET", "/api/v1/kb/builds", null), 200).path("builds").get(0).path("buildId").asText());

        JsonNode selected = json(send("POST", "/api/v1/kb/selection", "{\"pipelineId\":\"" + id + "\"}"), 200);

        assertEquals(id, selected.path("pipelineId").asText());
        JsonNode config = json(send("GET", "/api/v1/config", null), 200);
        assertEquals("pipeline", config.path("kbSource").asText());
        assertTrue(config.path("kbDb").asText().endsWith("kc_reference.db"));
        assertEquals(id, json(send("GET", "/api/v1/kb/builds", null), 200).path("builds").get(0).path("buildId").asText());
        assertTrue(pipeline(id).path("selected").asBoolean());
        assertEquals(409, send("DELETE", "/api/v1/kb/pipelines/" + id, "{}").statusCode(), "the KB in use is not deleted");

        json(send("POST", "/api/v1/kb/selection", "{\"startup\":true}"), 200);
        assertEquals("startup", json(send("GET", "/api/v1/config", null), 200).path("kbSource").asText());
        assertEquals(400, send("POST", "/api/v1/kb/selection", "{}").statusCode());
        assertEquals(404, send("POST", "/api/v1/kb/selection", "{\"pipelineId\":\"kb-none\"}").statusCode());
    }

    @Test
    void aBuildWithoutAValidatedDatabaseCannotBeSelectedAndDeleteRemovesItsFiles() throws Exception {
        launcher.exitCodes.put("shapes:validate", 1);
        addPackage();
        JsonNode created = json(send("POST", "/api/v1/kb/pipelines", "{}"), 202);
        String id = created.path("pipelineId").asText();
        assertFalse(json(send("GET", "/api/v1/kb/pipelines", null), 200).path("pipelines").get(0).path("selectable").asBoolean());
        assertEquals("FAILED", await(created.path("jobId").asText()));
        assertEquals(409, send("POST", "/api/v1/kb/selection", "{\"pipelineId\":\"" + id + "\"}").statusCode());
        assertTrue(Files.isDirectory(dir.resolve("work/kb/pipelines/" + id)));
        assertTrue(Files.isDirectory(dir.resolve("work/kb/proc/KB_OutputResults/staging/" + id)));

        json(send("DELETE", "/api/v1/kb/pipelines/" + id, "{}"), 200);

        assertFalse(Files.exists(dir.resolve("work/kb/pipelines/" + id)));
        assertFalse(Files.exists(dir.resolve("work/kb/proc/KB_OutputResults/staging/" + id)));
        assertEquals(404, send("GET", "/api/v1/kb/pipelines/" + id, null).statusCode());
        assertTrue(Files.exists(dir.resolve("work/kb/proc/KB_InputPackages/Pkg_input")), "the packages stay");
    }
}
