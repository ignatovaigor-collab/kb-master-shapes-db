package com.knowledgecoach.kb.studio.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.studio.AzureStatus;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.AssignService;
import com.knowledgecoach.kb.studio.assign.Names;
import com.knowledgecoach.kb.studio.assign.TitleService;
import com.knowledgecoach.kb.studio.instructions.InstructionService;
import com.knowledgecoach.kb.studio.jobs.JobRunner;
import com.knowledgecoach.kb.studio.jobs.JobStore;
import com.knowledgecoach.kb.studio.kb.KbPipelineService;
import com.knowledgecoach.kb.studio.kb.KbSelection;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;

/**
 * Purpose: the Studio's JSON routes: health, settings, KB builds, background jobs, title packages and rule assignment.
 * Place: registered on the Router by StudioServer; the Knowledge Base routes sit beside the Assign ones.
 * Contract: the KB is only opened read-only; no route returns a secret, a stack trace or a file outside the settings.
 * Verification: StudioServerTest.
 */
final class Api {

    private final StudioConfig config;
    private final Map<String, String> env;
    private final JobStore jobs;
    private final JobRunner runner;
    private final TitleService titles;
    private final AssignService assign;
    private final KbPipelineService kb;
    private final KbSelection selection;
    private final InstructionService instructions;
    private final ObjectMapper mapper;

    Api(StudioConfig config, Map<String, String> env, JobStore jobs, JobRunner runner, TitleService titles, AssignService assign,
            KbPipelineService kb, KbSelection selection, InstructionService instructions, ObjectMapper mapper) {
        this.config = config;
        this.env = env;
        this.jobs = jobs;
        this.runner = runner;
        this.titles = titles;
        this.assign = assign;
        this.kb = kb;
        this.selection = selection;
        this.instructions = instructions;
        this.mapper = mapper;
    }

    void register(Router router) {
        router.add("GET", "/health", r -> ok(mapper.createObjectNode().put("status", "ok").put("time", Instant.now().toString())));
        router.add("GET", "/api/v1/config", r -> ok(config()));
        router.add("GET", "/api/v1/kb/builds", r -> ok(kbBuilds()));
        router.add("GET", "/api/v1/jobs", r -> ok(mapper.createObjectNode().set("jobs", jobs.list(r.intQuery("limit", 100)))));
        router.add("GET", "/api/v1/jobs/{id}", r -> ok(job(r.params().get("id"))));
        router.add("GET", "/api/v1/jobs/{id}/log", r -> {
            job(r.params().get("id"));
            return ok(mapper.createObjectNode().set("lines", jobs.lines(r.params().get("id"), r.intQuery("after", 0), r.intQuery("limit", 500))));
        });
        router.add("POST", "/api/v1/jobs/{id}/cancel", r -> {
            job(r.params().get("id"));
            r.body();
            return ok(mapper.createObjectNode().put("status", runner.cancel(r.params().get("id"))));
        });
        registerAssign(router);
        registerKb(router);
        registerInstructions(router);
    }

    private void registerInstructions(Router router) {
        router.add("GET", "/api/v1/instructions", r -> ok(instructions.status()));
        router.add("POST", "/api/v1/instructions/import", r -> ok(instructions.importPrompts(Names.text(r.body(), "author", 100))));
        router.add("POST", "/api/v1/instructions/check", r -> {
            r.body();
            return ok(instructions.check());
        });
        router.add("GET", "/api/v1/instructions/prompts", r -> ok(mapper.createObjectNode().set("items", instructions.promptItems())));
        router.add("GET", "/api/v1/instructions/prompts/{key}/built-in", r -> ok(instructions.builtIn(Names.requireSafe(r.params().get("key"), "The key"))));
        router.add("GET", "/api/v1/instructions/cards", r -> ok(mapper.createObjectNode().set("items", instructions.cardItems())));
        router.add("GET", "/api/v1/instructions/cards/missing", r -> ok(mapper.createObjectNode().set("items", instructions.missingCards())));
        router.add("GET", "/api/v1/instructions/cards/export", r -> {
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(instructions.exportCards());
            return Router.Response.file(bytes, "application/json; charset=utf-8", "rule-cards-" + java.time.LocalDate.now() + ".json");
        });
        router.add("POST", "/api/v1/instructions/cards/import", r -> ok(instructions.importCards(r.body())));
        router.add("POST", "/api/v1/instructions/cards/{key}/draft",
                r -> new Router.Response(201, instructions.createDraft(Names.requireSafe(r.params().get("key"), "The key"), r.body())));
        router.add("GET", "/api/v1/instructions/audit", r -> ok(mapper.createObjectNode().set("items",
                instructions.audit(r.query().get("kind"), r.query().get("key"), r.intQuery("limit", 100)))));
        router.add("DELETE", "/api/v1/instructions/audit", r -> {
            r.body();
            return ok(mapper.createObjectNode().put("cleared", instructions.clearAudit()));
        });
        router.add("GET", "/api/v1/instructions/versions/{id}", r -> ok(instructions.version(longOf(r.params().get("id")))));
        router.add("GET", "/api/v1/instructions/snapshots/{id}", r -> {
            ObjectNode manifest = instructions.snapshotManifest(longOf(r.params().get("id")));
            if (manifest == null) throw new java.util.NoSuchElementException("Unknown snapshot " + r.params().get("id"));
            return ok(manifest);
        });
        router.add("POST", "/api/v1/instructions/versions/{id}/activate", r -> ok(instructions.activate(longOf(r.params().get("id")), r.body())));
        router.add("GET", "/api/v1/instructions/{kind}/{key}", r -> ok(instructions.item(r.params().get("kind"), Names.requireSafe(r.params().get("key"), "The key"))));
        router.add("GET", "/api/v1/instructions/cards/{key}/example-template",
                r -> ok(instructions.exampleTemplate(Names.requireSafe(r.params().get("key"), "The key"))));
        router.add("POST", "/api/v1/instructions/cards/{key}/examples/preview",
                r -> ok(instructions.previewExamples(Names.requireSafe(r.params().get("key"), "The key"), r.body())));
        router.add("POST", "/api/v1/instructions/{kind}/{key}/versions", r ->
                new Router.Response(201, instructions.createVersion(r.params().get("kind"), Names.requireSafe(r.params().get("key"), "The key"), r.body())));
    }

    private static long longOf(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new java.util.NoSuchElementException("Unknown version " + text);
        }
    }

    private static final String PIPELINE = "/api/v1/kb/pipelines/{id}";

    private void registerKb(Router router) {
        router.add("GET", "/api/v1/kb/packages", r -> ok(kb.packages().list()));
        router.add("POST", "/api/v1/kb/packages", r -> {
            JsonNode body = r.body();
            return new Router.Response(201, kb.packages().add(body.path("name").asText(null), body.path("sourcePath").asText(null)));
        });
        router.add("DELETE", "/api/v1/kb/packages/{name}", r -> {
            r.body();
            kb.packages().remove(r.params().get("name"));
            return ok(mapper.createObjectNode().put("removed", r.params().get("name")));
        });
        router.add("GET", "/api/v1/kb/pipelines", r -> ok(mapper.createObjectNode().set("pipelines", kb.pipelines())));
        router.add("POST", "/api/v1/kb/pipelines", r -> new Router.Response(202, kb.create(r.body().path("label").asText(null))));
        router.add("GET", PIPELINE, r -> ok(kb.pipeline(r.params().get("id"))));
        router.add("POST", PIPELINE + "/run", r -> {
            r.body();
            return accepted(kb.run(r.params().get("id")));
        });
        router.add("POST", PIPELINE + "/approve", r -> accepted(kb.approve(r.params().get("id"), r.body())));
        router.add("POST", PIPELINE + "/publish", r -> accepted(kb.publish(r.params().get("id"), r.body())));
        router.add("GET", PIPELINE + "/reports/{key}", r -> ok(kb.report(r.params().get("id"), r.params().get("key"))));
        router.add("DELETE", PIPELINE, r -> {
            r.body();
            kb.delete(r.params().get("id"));
            return ok(mapper.createObjectNode().put("deleted", r.params().get("id")));
        });
        router.add("GET", "/api/v1/kb/selection", r -> ok(kb.selection()));
        router.add("POST", "/api/v1/kb/selection", r -> ok(kb.select(r.body())));
    }

    private static final String TARGET = "/api/v1/titles/{title}/targets/{code}";

    private void registerAssign(Router router) {
        router.add("GET", "/api/v1/titles", r -> ok(mapper.createObjectNode().set("titles", titles.titles())));
        router.add("POST", "/api/v1/titles", r -> {
            JsonNode body = r.body();
            return new Router.Response(202, titles.register(body.path("name").asText(null), body.path("sourcePath").asText(null)));
        });
        router.add("GET", "/api/v1/titles/{title}", r -> ok(titles.title(r.params().get("title"))));
        router.add("DELETE", "/api/v1/titles/{title}", r -> ok(titles.remove(r.params().get("title"), r.body().path("confirm").asText(null))));
        router.add("POST", "/api/v1/titles/{title}/prepare", r -> accepted(titles.prepare(r.params().get("title"))));
        router.add("POST", "/api/v1/titles/{title}/rank-all", r -> accepted(assign.rankAll(r.params().get("title"), r.body())));
        router.add("POST", "/api/v1/titles/{title}/assign-all", r -> accepted(assign.assignAll(r.params().get("title"), r.body())));
        router.add("POST", "/api/v1/assignments/cleanup", r -> accepted(assign.cleanup(r.body().path("confirm").asText(null))));
        router.add("GET", "/api/v1/titles/{title}/targets", r -> ok(mapper.createObjectNode().set("targets", titles.targets(r.params().get("title")))));
        router.add("GET", "/api/v1/titles/{title}/results-summary", r -> ok(assign.resultsSummary(r.params().get("title"), dynamic(r))));
        router.add("GET", TARGET, r -> ok(assign.target(r.params().get("title"), r.params().get("code"))));
        router.add("POST", TARGET + "/rank-parents", r -> accepted(assign.rankParents(r.params().get("title"), r.params().get("code"), r.body())));
        router.add("GET", TARGET + "/parent", r -> ok(assign.parentDecision(r.params().get("title"), r.params().get("code"))));
        router.add("POST", TARGET + "/parent", r -> accepted(assign.decideParent(r.params().get("title"), r.params().get("code"), r.body())));
        router.add("POST", TARGET + "/assign", r -> accepted(assign.assign(r.params().get("title"), r.params().get("code"), r.body())));
        router.add("GET", TARGET + "/result", r -> ok(assign.result(r.params().get("title"), r.params().get("code"), dynamic(r))));
        router.add("GET", TARGET + "/files", r -> ok(assign.files(r.params().get("title"), r.params().get("code"), dynamic(r))));
        router.add("GET", TARGET + "/progress", r -> ok(assign.progress(r.params().get("title"), r.params().get("code"), dynamic(r))));
        router.add("GET", TARGET + "/llm-calls", r -> ok(assign.llmCalls(r.params().get("title"), r.params().get("code"), dynamic(r))));
        router.add("GET", TARGET + "/llm-calls/{pass}/system-prompt",
                r -> ok(assign.llmSystemPrompt(r.params().get("title"), r.params().get("code"), dynamic(r), r.params().get("pass"))));
        router.add("GET", TARGET + "/llm-calls/{pass}/{chunk}",
                r -> ok(assign.llmCall(r.params().get("title"), r.params().get("code"), dynamic(r), r.params().get("pass"), r.params().get("chunk"))));
        router.add("POST", TARGET + "/open-folder", r -> {
            JsonNode body = r.body();
            assign.openFolder(r.params().get("title"), r.params().get("code"), body.path("what").asText(null), AssignService.isDynamic(body.path("mode").asText(null)));
            return ok(mapper.createObjectNode().put("opened", true));
        });
        router.add("POST", TARGET + "/export", r -> {
            AssignService.Export export = assign.export(r.params().get("title"), r.params().get("code"), AssignService.isDynamic(r.body().path("mode").asText(null)));
            return ok(export.summary());
        });
        router.add("GET", TARGET + "/export/file", r -> {
            AssignService.Export export = assign.latestExport(r.params().get("title"), r.params().get("code"), dynamic(r));
            if (export == null) throw new HttpError(404, "Nothing exported yet for " + r.params().get("code"));
            return Router.Response.file(java.nio.file.Files.readAllBytes(export.file()), "text/html; charset=utf-8", export.fileName());
        });
    }

    /** The mode of a read request: dynamic when absent (every run is one); ?mode=static reads a legacy result. */
    private static boolean dynamic(Router.Request r) {
        return AssignService.isDynamic(r.query().get("mode"));
    }

    private Router.Response accepted(String jobId) {
        return new Router.Response(202, mapper.createObjectNode().put("jobId", jobId));
    }

    private Router.Response ok(JsonNode body) {
        return new Router.Response(200, body);
    }

    private ObjectNode job(String id) throws SQLException {
        ObjectNode job = jobs.get(id);
        if (job == null) throw new HttpError(404, "Unknown job " + id);
        return job;
    }

    /** Paths and yes/no facts only; the Azure file is tested, never read out. */
    private ObjectNode config() {
        ObjectNode out = mapper.createObjectNode();
        out.put("kbDb", selection.get().toString());
        out.put("kbDbFound", Files.isRegularFile(selection.get()));
        out.put("kbSource", selection.pipelineId() == null ? "startup" : "pipeline");
        out.put("kbPipelineId", selection.pipelineId());
        out.put("startupKbDb", config.kbDb().toString());
        out.put("runDb", config.runDb().toString());
        out.put("runDbFound", Files.isRegularFile(config.runDb()));
        out.put("workDir", config.workDir().toString());
        out.put("workers", config.workers());
        AzureStatus azure = AzureStatus.read(config.azureConfig(), env);
        ObjectNode a = out.putObject("azure");
        a.put("configFile", config.azureConfig().toString());
        a.put("fileFound", azure.fileFound());
        a.put("keyPresent", azure.keyPresent());
        a.put("endpointHttps", azure.endpointHttps());
        a.put("configured", azure.configured());
        a.put("model", azure.model());
        a.put("reasoningEffort", azure.reasoningEffort());
        a.put("maxCompletionTokens", azure.maxCompletionTokens());
        a.put("timeoutSeconds", azure.timeoutSeconds());
        a.put("workers", azure.workers());
        return out;
    }

    private ObjectNode kbBuilds() throws SQLException {
        if (!Files.isRegularFile(selection.get())) throw new HttpError(404, "KB database not found: " + selection.get());
        KbDatabase kbDatabase;
        try {
            kbDatabase = KbDatabase.open(selection.get());
        } catch (IllegalStateException e) {
            throw new HttpError(409, e.getMessage());
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("file", kbDatabase.file().toString());
        out.put("schemaVersion", kbDatabase.schemaVersion());
        ArrayNode builds = out.putArray("builds");
        for (KbDatabase.BuildInfo b : kbDatabase.builds()) {
            ObjectNode node = builds.addObject();
            node.put("buildId", b.buildId());
            node.put("status", b.status());
            node.put("createdAt", b.createdAt());
            node.put("active", b.active());
            node.put("usable", b.usable());
            node.put("shadowOnly", b.shadowOnly());
        }
        return out;
    }
}
