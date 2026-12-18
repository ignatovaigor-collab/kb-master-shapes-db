package com.knowledgecoach.kb.studio.assign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.AzureStatus;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.instructions.InstructionService;
import com.knowledgecoach.kb.studio.jobs.JobRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Purpose: drives the assignment of a prepared document, parents to export, and sums up a title's results.
 * Place: runs the assigner jar's commands as jobs and reads their files; it holds no rules logic of its own.
 * Contract: one action at a time per document; assigning needs a CONFIRMED parent and a configured Azure model.
 * Verification: AssignFlowTest.
 */
public final class AssignService {

    /** The exported CMS file and its summary. */
    public record Export(Path file, String fileName, ObjectNode summary) {}

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String TRUST_RATIONALE = "Auto-confirmed (I trust the system): the top-ranked KB source was accepted without a manual review.";
    private static final java.util.Set<String> RANKABLE = java.util.Set.of("NEW", "FAILED");
    private static final java.util.Set<String> CONFIRMABLE = java.util.Set.of("NEW", "FAILED", "PARENT_RANKED");
    private static final java.util.Set<String> RERANKABLE = java.util.Set.of("NEW", "FAILED", "PARENT_RANKED", "PARENT_CONFIRMED", "NO_VALID_PARENT");

    private final StudioConfig config;
    private final Map<String, String> env;
    private final TitleStore store;
    private final JobRunner runner;
    private final ToolLauncher launcher;
    private final ToolRunner tools;
    private final ObjectMapper mapper;
    private final Map<String, String> busy = new HashMap<>();
    private final java.util.function.Supplier<Path> kbDb;
    private final FolderOpener opener;
    private final InstructionService instructions;

    public AssignService(StudioConfig config, Map<String, String> env, TitleStore store, JobRunner runner,
            ToolLauncher launcher, ObjectMapper mapper, java.util.function.Supplier<Path> kbDb, FolderOpener opener,
            InstructionService instructions) {
        this.kbDb = kbDb;
        this.opener = opener;
        this.instructions = instructions;
        this.config = config;
        this.env = env;
        this.store = store;
        this.runner = runner;
        this.launcher = launcher;
        this.tools = new ToolRunner(launcher);
        this.mapper = mapper;
    }

    public ObjectNode target(String titleId, String code) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        target.put("busy", isBusy(titleId, code));
        target.put("jobId", activeJob(titleId, code));
        return target;
    }

    // ------------------------------------------------------------------ parent

    /** Body (optional): {trust: true, analyst} also confirms the top-ranked source under that name. */
    public String rankParents(String titleId, String code, JsonNode body) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        return parentJob(titleId, code, target, "rank-parents", "Rank KB parents for " + code, trustArgs(body));
    }

    /**
     * Ranks, in one job and one assigner process (the KB loads once), every document not ranked yet; with trust also those
     * only recommended. Documents already confirmed, declared without a parent, assigned or busy are left as they are.
     * With {@code again: true} the confirmed and no-valid-parent documents are ranked too, which clears those decisions;
     * assigned and busy documents are still left alone.
     */
    public String rankAll(String titleId, JsonNode body) throws SQLException {
        if (!Names.safe(titleId) || store.title(titleId) == null) throw new NoSuchElementException("Unknown title " + titleId);
        List<String> extra = trustArgs(body);
        java.util.Set<String> wanted = body.path("again").asBoolean(false) ? RERANKABLE : extra.isEmpty() ? RANKABLE : CONFIRMABLE;
        requireParentRanking();
        List<String> codes = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        ArrayNode targets = mapper.createArrayNode();
        try {
            for (JsonNode target : store.targets(titleId)) {
                String code = target.path("code").asText();
                if (!wanted.contains(target.path("stage").asText())) continue;
                String key = tryAcquire(titleId, code);
                if (key == null) continue;
                keys.add(key);
                codes.add(code);
                targets.addObject().put("target", target.path("enrichedPath").asText()).put("outDir", workDir(titleId, code).toString());
            }
            if (codes.isEmpty()) throw new IllegalStateException("No document is waiting for a ranking");
            Path targetsFile = config.workDir().resolve("titles").resolve(titleId).resolve("rank-all.targets.json");
            try {
                Files.createDirectories(targetsFile.getParent());
                mapper.writeValue(targetsFile.toFile(), targets);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot write " + targetsFile + ": " + e.getMessage(), e);
            }
            List<String> command = ToolRunner.command(config.assignerJar(), concat(List.of("select-parents", "--kb-db", kbDb.get().toString(),
                    "--targets", targetsFile.toString(), "--config", config.parentRankingConfig().toString()), extra));
            String id = runner.submit("rank-all", "Rank KB parents for " + codes.size() + " documents of " + titleId,
                    context -> rankBatch(context, titleId, codes, keys, command), () -> keys.forEach(this::release));
            synchronized (this) {
                for (String key : keys) if (busy.containsKey(key)) busy.put(key, id);
            }
            return id;
        } catch (SQLException | RuntimeException e) {
            keys.forEach(this::release);
            throw e;
        }
    }

    private void rankBatch(JobRunner.JobContext context, String titleId, List<String> codes, List<String> keys, List<String> command) throws Exception {
        int total = codes.size();
        boolean[] reported = new boolean[total];
        int[] failed = {0};
        int[] done = {0};
        context.progress(0, total, "Loading the KB once for " + total + " documents");
        try {
            int exit = tools.run(context, config.workDir().resolve("titles").resolve(titleId), command, line -> {
                context.log(line);
                onBatchResult(context, line, titleId, codes, keys, reported, failed, done);
            });
            String why = exit != 0 ? "select-parents failed with exit code " + exit + "; see the job log" : "The batch did not report this document";
            for (int i = 0; i < total; i++) {
                if (!reported[i]) store.setStage(titleId, codes.get(i), "FAILED", why);
            }
            if (exit != 0) throw new IllegalStateException(why);
            context.progress(total, total, "Done");
            context.log("Ranked " + (total - failed[0]) + " of " + total + " documents" + (failed[0] > 0 ? "; " + failed[0] + " failed, see each document" : ""));
        } finally {
            keys.forEach(this::release);
        }
    }

    /** One RESULT line of select-parents: the document's decision is recorded and its slot freed at once. */
    private void onBatchResult(JobRunner.JobContext context, String line, String titleId, List<String> codes, List<String> keys,
            boolean[] reported, int[] failed, int[] done) {
        String[] part = line.split("\t", 4);
        if (part.length < 3 || !"RESULT".equals(part[0])) return;
        int index;
        try {
            index = Integer.parseInt(part[2]);
        } catch (NumberFormatException e) {
            return;
        }
        if (index < 0 || index >= codes.size() || reported[index]) return;
        reported[index] = true;
        String code = codes.get(index);
        try {
            if ("OK".equals(part[1])) {
                recordDecision(titleId, code);
            } else {
                failed[0]++;
                store.setStage(titleId, code, "FAILED", part.length > 3 ? part[3] : "The ranking failed");
            }
        } catch (Exception e) {
            failed[0]++;
            try {
                store.setStage(titleId, code, "FAILED", message(e));
            } catch (SQLException ignored) {
                // The job log already holds the line; the next action corrects the stage.
            }
        } finally {
            release(keys.get(index));
        }
        context.progress(++done[0], codes.size(), "Ranked " + code);
    }

    private static List<String> trustArgs(JsonNode body) {
        if (!body.path("trust").asBoolean(false)) return List.of();
        return List.of("--confirm-top", "--analyst", Names.text(body, "analyst", 100), "--rationale", TRUST_RATIONALE);
    }

    /** Body: {confirm: "AID-301" or 91, analyst, rationale} or {noValidParent: true, analyst, rationale}. */
    public String decideParent(String titleId, String code, JsonNode body) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        String analyst = Names.text(body, "analyst", 100);
        String rationale = Names.text(body, "rationale", 1_000);
        boolean none = body.path("noValidParent").asBoolean(false);
        JsonNode confirm = body.path("confirm");
        List<String> extra = new ArrayList<>();
        if (none) {
            if (!confirm.isMissingNode() && !confirm.isNull()) throw new IllegalArgumentException("Give confirm or noValidParent, not both");
            extra.add("--no-valid-parent");
        } else {
            String which = confirm.isNumber() ? confirm.asText() : confirm.isTextual() ? confirm.asText().trim() : "";
            if (!Names.safe(which)) throw new IllegalArgumentException("confirm must be a KB document id or a form code");
            extra.add("--confirm");
            extra.add(which);
        }
        extra.addAll(List.of("--analyst", analyst, "--rationale", rationale));
        return parentJob(titleId, code, target, none ? "no-valid-parent" : "confirm-parent",
                (none ? "No valid parent for " : "Confirm parent of ") + code, extra);
    }

    /** The parent decision file the assigner wrote: mode, parent, and the ranked candidates. */
    public JsonNode parentDecision(String titleId, String code) throws SQLException, IOException {
        requireTarget(titleId, code);
        Path file = decisionFile(titleId, code);
        if (!Files.isRegularFile(file)) throw new NoSuchElementException("No parent decision yet for " + code + "; rank the parents first");
        return mapper.readTree(file.toFile());
    }

    private String parentJob(String titleId, String code, ObjectNode target, String kind, String title, List<String> extra) throws SQLException {
        requireParentRanking();
        String key = acquire(titleId, code);
        try {
            List<String> command = parentCommand(titleId, code, target, extra);
            return submit(key, kind, title, context -> {
                try {
                    runParentCommand(context, titleId, code, command);
                } catch (JobRunner.JobCancelledException e) {
                    throw e;
                } catch (Exception e) {
                    store.setStage(titleId, code, "FAILED", message(e));
                    throw e;
                } finally {
                    release(key);
                }
            }, () -> { });
        } catch (SQLException | RuntimeException e) {
            release(key);
            throw e;
        }
    }

    private void requireParentRanking() {
        requireKbAndAssigner();
        if (!Files.isRegularFile(config.parentRankingConfig())) {
            throw new IllegalStateException("Parent ranking settings not found: " + config.parentRankingConfig());
        }
    }

    private List<String> parentCommand(String titleId, String code, ObjectNode target, List<String> extra) {
        return ToolRunner.command(config.assignerJar(), concat(List.of("select-parent", "--kb-db", kbDb.get().toString(),
                "--target", target.path("enrichedPath").asText(), "--config", config.parentRankingConfig().toString(),
                "--out-dir", workDir(titleId, code).toString()), extra));
    }

    /** Runs select-parent and records the decision it wrote as the stage and parent of the document. */
    private void runParentCommand(JobRunner.JobContext context, String titleId, String code, List<String> command) throws Exception {
        context.log("Loading the KB and ranking parents (about 15 seconds)");
        int exit = tools.run(context, workDir(titleId, code), command);
        if (exit != 0) throw new IllegalStateException("select-parent failed with exit code " + exit + "; see the job log");
        recordDecision(titleId, code);
    }

    /** Reads the decision file the assigner wrote and sets the parent and the stage of the document from it. */
    private void recordDecision(String titleId, String code) throws Exception {
        JsonNode decision = mapper.readTree(decisionFile(titleId, code).toFile());
        String mode = decision.path("mode").asText();
        store.setParent(titleId, code, mode, decision.path("parentFormCode").asText(null));
        store.setStage(titleId, code, switch (mode) {
            case "CONFIRMED" -> "PARENT_CONFIRMED";
            case "NO_VALID_PARENT" -> "NO_VALID_PARENT";
            default -> "PARENT_RANKED";
        }, null);
    }

    // ------------------------------------------------------------------ assign

    /**
     * What one document's assignment runs: its run id, work folder, instruction snapshot and the six tool commands in order;
     * {@code before} is the stage and message to go back to.
     */
    private record Plan(String titleId, String code, String runId, Path work, List<List<String>> steps, long snapshotId,
            String[] before) {}

    private static final String[] STEP_NAMES = {"Match rules", "Judge (LLM pass 1)", "Extend (LLM pass 2)", "Suggest other rule types (LLM pass 3)",
        "Markup controls and hierarchy (LLM pass 4)", "Consolidate"};
    /** Suggest and Markup are optional: when one fails the result is made without it. */
    private static final java.util.Set<Integer> OPTIONAL_STEPS = java.util.Set.of(3, 4);
    private static final String[] OPTIONAL_LOSS = {null, null, null, "suggestions", "controls and child rows", null};

    private void requireAssignable() {
        requireKbAndAssigner();
        if (!AzureStatus.read(config.azureConfig(), env).configured()) {
            throw new IllegalStateException("Azure OpenAI is not configured: set endpoint and apiKey in " + config.azureConfig());
        }
        if (!Files.isRegularFile(config.ruleCatalog())) {
            throw new IllegalStateException("The rule catalog is missing: " + config.ruleCatalog());
        }
    }

    private boolean hasConfirmedDecision(String titleId, String code) throws IOException {
        Path decision = decisionFile(titleId, code);
        return Files.isRegularFile(decision) && "CONFIRMED".equals(mapper.readTree(decision.toFile()).path("mode").asText());
    }

    /** A plan that uses the snapshot's prompts and rule cards; its runs and files are kept apart in the document's dynamic folder. */
    private Plan plan(String titleId, String code, ObjectNode target, InstructionService.Snapshot snap, boolean offerGated, String markupConfidence) {
        String runId = "studiodyn-" + titleId + "-" + code + "-" + LocalDateTime.now(ZoneOffset.UTC).format(STAMP);
        Path work = base(titleId, code, true);
        String enriched = target.path("enrichedPath").asText();
        String kb = kbDb.get().toString();
        String runDb = config.runDb().toString();
        String azure = config.azureConfig().toString();
        String cards = snap.cards().toString();
        List<List<String>> steps = new ArrayList<>();
        steps.add(ToolRunner.command(config.assignerJar(), concat(List.of("match-rules", "--kb-db", kb, "--target", enriched,
                "--parent-decision", decisionFile(titleId, code).toString(), "--run-db", runDb, "--run-id", runId), siblingArgs(titleId))));
        steps.add(ToolRunner.command(config.assignerJar(), concat(List.of("judge", "--kb-db", kb, "--run-db", runDb, "--run-id", runId,
                "--target", enriched, "--rule-catalog", config.ruleCatalog().toString(), "--rule-cards", cards,
                "--config", azure, "--out-dir", work.resolve("packets").toString(), "--package-name", code + " via Studio"),
                promptArgs(snap, snap.placementPrompt()))));
        steps.add(ToolRunner.command(config.assignerJar(), concat(List.of("extend", "--run-db", runDb, "--run-id", runId, "--config", azure,
                "--out-dir", work.resolve("packets").toString()), promptArgs(snap, snap.extensionPrompt()))));
        steps.add(ToolRunner.command(config.assignerJar(), concat(concat(List.of("suggest", "--run-db", runDb, "--run-id", runId, "--target", enriched,
                "--rule-catalog", config.ruleCatalog().toString(), "--rule-cards", cards,
                "--config", azure, "--out-dir", work.resolve("packets").toString()), concat(familyArgs(), offerGated ? List.of("--offer-gated") : List.of())),
                promptArgs(snap, snap.suggestionPrompt()))));
        steps.add(ToolRunner.command(config.assignerJar(), concat(concat(concat(List.of("markup", "--kb-db", kb, "--run-db", runDb, "--run-id", runId,
                "--target", enriched, "--config", azure, "--out-dir", work.resolve("packets").toString(), "--package-name", code + " markup"),
                mappingArgs()), markupArgs(markupConfidence)), promptArgs(snap, snap.markupPrompt()))));
        steps.add(ToolRunner.command(config.assignerJar(), concat(concat(List.of("consolidate", "--run-db", runDb, "--run-id", runId,
                "--kb-db", kb, "--target", enriched, "--out-dir", work.resolve("consolidated").toString()), mappingArgs()), markupArgs(markupConfidence))));
        String[] before = {target.path("stage").asText(), target.path("message").asText(null)};
        return new Plan(titleId, code, runId, work, steps, snap.id(), before);
    }

    private static List<String> promptArgs(InstructionService.Snapshot snap, Path prompt) {
        return List.of("--prompt-file", prompt.toString(), "--prompt-version", snap.label());
    }

    /** MEDIUM lets the assigner apply medium-confidence controls too; HIGH needs no option (the assigner's own default). */
    private static List<String> markupArgs(String confidence) {
        return "MEDIUM".equals(confidence) ? List.of("--markup-controls-confidence", "MEDIUM") : List.of();
    }

    private static String markupConfidenceOf(JsonNode body) {
        return body.path("markupMedium").asBoolean(true) ? "MEDIUM" : "HIGH";
    }

    /** The markup confidence a result was made with, so a later consolidation or export keeps it; HIGH when there is none. */
    private String storedMarkupConfidence(Path resultFile) {
        try {
            return Files.isRegularFile(resultFile) ? mapper.readTree(resultFile.toFile()).path("policy").path("markupControlsConfidence").asText("HIGH") : "HIGH";
        } catch (IOException e) {
            return "HIGH";
        }
    }

    /** A new run replaces the document's earlier result: its runs leave the run database and its run folders go. */
    private void replaceEarlierResult(JobRunner.JobContext context, Plan plan) throws Exception {
        store.clearDynamicRun(plan.titleId(), plan.code());
        store.startDynamicRun(plan.titleId(), plan.code(), plan.runId(), plan.snapshotId());
        context.log("Removing the earlier result of " + plan.code());
        String prefix = "studiodyn-" + plan.titleId() + "-" + plan.code() + "-";
        int exit = tools.run(context, plan.work(), ToolRunner.command(config.assignerJar(), "purge-runs", "--run-db", config.runDb().toString(),
                "--run-prefix", prefix));
        if (exit != 0) throw new IllegalStateException("Removing the earlier result failed with exit code " + exit + "; see the job log");
        clearFolders(plan.work());
    }

    private void clearFolders(Path base) throws IOException {
        for (String name : List.of("packets", "consolidated", "export")) FileTools.deleteInside(config.workDir(), base.resolve(name));
    }

    /** The run finished: it sets its own record and the stage of the document. */
    private void finishPlan(Plan plan, String text) throws SQLException {
        store.finishDynamicRun(plan.titleId(), plan.code(), plan.runId(), "ASSIGNED", text);
        store.setStage(plan.titleId(), plan.code(), "ASSIGNED", text);
    }

    /** The run failed after its work started: the earlier result is gone, so a document that had one is left without a result. */
    private void failPlan(Plan plan, String why) throws SQLException {
        store.finishDynamicRun(plan.titleId(), plan.code(), plan.runId(), "FAILED", why);
        boolean hadResult = "ASSIGNED".equals(plan.before()[0]);
        store.setStage(plan.titleId(), plan.code(), hadResult ? "PARENT_CONFIRMED" : plan.before()[0], hadResult ? null : plan.before()[1]);
    }

    /** Runs the six steps of one document and sets its stage; the job's own progress is reported only when it is this document's job. */
    private void runChain(JobRunner.JobContext context, Plan plan, boolean ownJob) throws Exception {
        replaceEarlierResult(context, plan);
        for (int i = 0; i < plan.steps().size(); i++) {
            context.checkCancelled();
            if (ownJob) context.progress(i, plan.steps().size(), STEP_NAMES[i]);
            context.log("Step " + (i + 1) + " of " + plan.steps().size() + ": " + STEP_NAMES[i]);
            store.setStage(plan.titleId(), plan.code(), "ASSIGNING", STEP_NAMES[i]);
            int exit = tools.run(context, plan.work(), plan.steps().get(i));
            if (exit != 0 && OPTIONAL_STEPS.contains(i)) {
                context.log(STEP_NAMES[i] + " failed with exit code " + exit + "; the result is made without " + OPTIONAL_LOSS[i]);
                continue;
            }
            if (exit != 0) throw new IllegalStateException(STEP_NAMES[i] + " failed with exit code " + exit + "; see the job log");
        }
        JsonNode summary = mapper.readTree(consolidatedFile(plan.work(), plan.code(), plan.runId()).toFile()).path("summary");
        finishPlan(plan, summary.path("applied").asInt() + " of " + summary.path("items").asInt() + " items analyzed (pass 1 + pass 2)");
        if (ownJob) context.progress(plan.steps().size(), plan.steps().size(), "Done");
    }

    /**
     * Match, judge, extend, suggest, markup and consolidate in one job; needs a CONFIRMED parent decision. Body (optional):
     * {examples: [rule ids], offerGated, markupMedium}; the run uses the active prompts and rule cards, frozen as a snapshot.
     * offerGated also offers pass 3 the LOW and NONE rated rule types (suggest --offer-gated); markupMedium (default true) applies
     * medium-confidence controls too, false keeps controls at HIGH only.
     */
    public String assign(String titleId, String code, JsonNode body) throws SQLException, IOException {
        ObjectNode target = requireTarget(titleId, code);
        requireInstructionRun(body.path("mode").asText(null));
        boolean offerGated = body.path("offerGated").asBoolean(false);
        java.util.Set<String> examples = examplesOf(body);
        requireAssignable();
        if (!hasConfirmedDecision(titleId, code)) throw new IllegalStateException("Confirm the KB parent of " + code + " before assigning rules");
        String key = acquire(titleId, code);
        Plan plan = null;
        try {
            plan = plan(titleId, code, target, instructions.snapshot(examples), offerGated, markupConfidenceOf(body));
            Plan chosen = plan;
            store.setStage(titleId, code, "ASSIGNING", "Starting");
            return submit(key, "assign", "Assign rules to " + code + " (Dynamic instructions)", context -> {
                try {
                    runChain(context, chosen, true);
                } catch (JobRunner.JobCancelledException e) {
                    abandonPlan(chosen, "Cancelled during assignment");
                    throw e;
                } catch (Exception e) {
                    failPlan(chosen, message(e));
                    throw e;
                } finally {
                    release(key);
                }
            }, () -> resetStage(chosen, "Cancelled before it started"));
        } catch (SQLException | RuntimeException e) {
            release(key);
            try {
                if (plan != null) store.setStage(titleId, code, plan.before()[0], plan.before()[1]);
            } catch (SQLException ignored) {
                // The original error is the one to report.
            }
            throw e;
        }
    }

    /**
     * Assigns, in one job and one document after another, every document with a confirmed source: new ones, failed ones
     * and, when replaceAssigned is true, assigned ones too (each replaces its earlier result when its turn
     * comes). A failing document does not stop the rest; Cancel returns the unstarted ones. Body: {replaceAssigned, examples,
     * offerGated, markupMedium}.
     */
    public String assignAll(String titleId, JsonNode body) throws SQLException, IOException {
        if (!Names.safe(titleId) || store.title(titleId) == null) throw new NoSuchElementException("Unknown title " + titleId);
        boolean replaceAssigned = body.path("replaceAssigned").asBoolean(false);
        boolean offerGated = body.path("offerGated").asBoolean(false);
        requireInstructionRun(body.path("mode").asText(null));
        java.util.Set<String> examples = examplesOf(body);
        requireAssignable();
        List<Plan> plans = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        try {
            List<JsonNode> eligible = new ArrayList<>();
            int assigned = 0;
            for (JsonNode t : store.targets(titleId)) {
                String stage = t.path("stage").asText();
                boolean again = "FAILED".equals(stage) && "CONFIRMED".equals(t.path("parentMode").asText());
                boolean assignedStage = "ASSIGNED".equals(stage);
                String code = t.path("code").asText();
                if (!("PARENT_CONFIRMED".equals(stage) || again || assignedStage) || !hasConfirmedDecision(titleId, code)) continue;
                boolean hasResult = "ASSIGNED".equals(t.path("dynamic").path("state").asText());
                if (hasResult) assigned++;
                eligible.add(t);
            }
            if (assigned > 0 && !replaceAssigned) {
                throw new IllegalStateException(assigned + " of the documents are already assigned and their results would be replaced; confirm to go on");
            }
            InstructionService.Snapshot snapshot = !eligible.isEmpty() ? instructions.snapshot(examples) : null;
            for (JsonNode t : eligible) {
                String code = t.path("code").asText();
                String key = tryAcquire(titleId, code);
                if (key == null) continue;
                keys.add(key);
                plans.add(plan(titleId, code, (ObjectNode) t, snapshot, offerGated, markupConfidenceOf(body)));
                store.setStage(titleId, code, "ASSIGNING", "Waiting for its turn");
            }
            if (plans.isEmpty()) throw new IllegalStateException("No document with a confirmed KB source is waiting for an assignment");
            String id = runner.submit("assign-all", "Assign rules to " + plans.size() + " documents of " + titleId + " (Dynamic instructions)",
                    context -> assignBatch(context, plans, keys), () -> {
                        for (Plan p : plans) resetStage(p, "Cancelled before it started");
                        keys.forEach(this::release);
                    });
            synchronized (this) {
                for (String key : keys) if (busy.containsKey(key)) busy.put(key, id);
            }
            return id;
        } catch (SQLException | RuntimeException e) {
            for (Plan p : plans) resetStage(p, "The assignment could not be started");
            keys.forEach(this::release);
            throw e;
        }
    }

    private void assignBatch(JobRunner.JobContext context, List<Plan> plans, List<String> keys) throws Exception {
        int total = plans.size();
        int failed = 0;
        int next = 0;
        boolean running = false;
        boolean[] freed = new boolean[total];
        try {
            for (; next < total; next++) {
                Plan plan = plans.get(next);
                context.checkCancelled();
                context.progress(next, total, "Assigning " + plan.code());
                context.log("Document " + (next + 1) + " of " + total + ": " + plan.code());
                running = true;
                try {
                    runChain(context, plan, false);
                } catch (JobRunner.JobCancelledException e) {
                    abandonPlan(plan, "Cancelled during assignment");
                    throw e;
                } catch (Exception e) {
                    failed++;
                    failPlan(plan, message(e));
                    context.log("Failed: " + message(e));
                } finally {
                    release(keys.get(next));
                    freed[next] = true;
                }
                running = false;
            }
            context.progress(total, total, "Done");
            context.log("Assigned " + (total - failed) + " of " + total + " documents" + (failed > 0 ? "; " + failed + " failed, see each document" : ""));
        } catch (JobRunner.JobCancelledException e) {
            for (int i = running ? next + 1 : next; i < total; i++) resetStage(plans.get(i), "Cancelled before it started");
            throw e;
        } finally {
            for (int i = 0; i < total; i++) if (!freed[i]) release(keys.get(i));
        }
    }

    /** Cancelled or failed before the run's work started: the earlier result is untouched and is shown again. */
    private void resetStage(Plan plan, String why) {
        try {
            store.finishDynamicRun(plan.titleId(), plan.code(), plan.runId(), "FAILED", why);
            store.setStage(plan.titleId(), plan.code(), plan.before()[0], plan.before()[1]);
        } catch (SQLException ignored) {
            // The next action on the document corrects the stage.
        }
    }

    /** Cancelled while it ran: the earlier result is already deleted, so the stage is set as after a failure. */
    private void abandonPlan(Plan plan, String why) {
        try {
            failPlan(plan, why);
        } catch (SQLException ignored) {
            // The next action on the document corrects the stage.
        }
    }

    /**
     * Removes every run the Studio made, with its folders, and puts each document back to its KB source decision.
     * Needs the word CLEAN; every document must be idle. Returns the id of the job doing it.
     */
    public String cleanup(String confirm) throws SQLException, IOException {
        if (!"CLEAN".equals(confirm)) throw new IllegalArgumentException("Type CLEAN to confirm the clean-up");
        requireAssigner();
        List<String[]> documents = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        try {
            for (JsonNode title : store.titles()) {
                String titleId = title.path("titleId").asText();
                for (JsonNode t : store.targets(titleId)) {
                    String code = t.path("code").asText();
                    String key = tryAcquire(titleId, code);
                    if (key == null) throw new IllegalStateException("An action is running on " + code + "; wait until it ends, then clean up");
                    keys.add(key);
                    documents.add(new String[] {titleId, code});
                }
            }
            String id = runner.submit("cleanup", "Clean up all assignment results", context -> cleanNow(context, documents, keys),
                    () -> keys.forEach(this::release));
            synchronized (this) {
                for (String key : keys) if (busy.containsKey(key)) busy.put(key, id);
            }
            return id;
        } catch (SQLException | RuntimeException e) {
            keys.forEach(this::release);
            throw e;
        }
    }

    private void cleanNow(JobRunner.JobContext context, List<String[]> documents, List<String> keys) throws Exception {
        int total = documents.size() + 1;
        try {
            context.progress(0, total, "Removing the runs from the run database");
            int exit = tools.run(context, config.workDir(), ToolRunner.command(config.assignerJar(), "purge-runs", "--run-db",
                    config.runDb().toString(), "--run-prefix", "studiodyn-"));
            if (exit != 0) throw new IllegalStateException("purge-runs failed with exit code " + exit + "; see the job log");
            exit = tools.run(context, config.workDir(), ToolRunner.command(config.assignerJar(), "purge-runs", "--run-db",
                    config.runDb().toString(), "--run-prefix", "studio-", "--vacuum"));
            if (exit != 0) throw new IllegalStateException("purge-runs failed with exit code " + exit + "; see the job log");
            int done = 1;
            for (String[] document : documents) {
                clearFolders(workDir(document[0], document[1]));
                FileTools.deleteInside(config.workDir(), base(document[0], document[1], true));
                store.setRun(document[0], document[1], null);
                store.clearDynamicRun(document[0], document[1]);
                if (Files.isRegularFile(decisionFile(document[0], document[1]))) recordDecision(document[0], document[1]);
                else store.setStage(document[0], document[1], "NEW", null);
                context.progress(done++, total, "Cleaned " + document[1]);
            }
            int jobs = runner.deleteFinished(List.of("assign", "assign-all"));
            context.log("Cleaned " + documents.size() + " documents; " + jobs + " earlier assignment jobs were forgotten");
            context.progress(total, total, "Done");
        } finally {
            keys.forEach(this::release);
        }
    }

    private List<String> mappingArgs() {
        return Files.isRegularFile(config.ruleMapping()) ? List.of("--rule-mapping", config.ruleMapping().toString()) : List.of();
    }

    /**
     * The title's documents that have a confirmed KB parent, with their files, written for the assigner: a rule that points into
     * another KB form is looked up in the document whose parent is that form. Empty when no document has a confirmed parent.
     */
    private List<String> siblingArgs(String titleId) {
        try {
            ArrayNode list = mapper.createArrayNode();
            for (JsonNode t : store.targets(titleId)) {
                String code = t.path("code").asText();
                Path decision = decisionFile(titleId, code);
                if (!Files.isRegularFile(decision)) continue;
                JsonNode d = mapper.readTree(decision.toFile());
                if (!"CONFIRMED".equals(d.path("mode").asText()) || !d.path("parentDocumentId").canConvertToLong()) continue;
                String html = t.path("htmlPath").asText(null);
                Path sidecar = html == null ? null : metadataOf(Path.of(html));
                ObjectNode sibling = list.addObject();
                sibling.put("code", code);
                sibling.put("parentDocumentId", d.path("parentDocumentId").asLong());
                sibling.put("target", t.path("enrichedPath").asText(null));
                sibling.put("html", html);
                sibling.put("metadata", sidecar == null ? null : sidecar.toString());
            }
            if (list.isEmpty()) return List.of();
            Path file = config.workDir().resolve("titles").resolve(titleId).resolve("siblings.json");
            Files.createDirectories(file.getParent());
            mapper.writeValue(file.toFile(), mapper.createObjectNode().set("siblings", list));
            return List.of("--siblings", file.toString());
        } catch (IOException | SQLException e) {
            return List.of();
        }
    }

    /** Package layout: <root>/Html/<path>.html has its sidecar at <root>/Metadata/<path>.html.metadata.properties.xml. */
    private static Path metadataOf(Path html) {
        Path absolute = html.toAbsolutePath().normalize();
        for (Path folder = absolute.getParent(); folder != null; folder = folder.getParent()) {
            if (folder.getFileName() != null && "Html".equals(folder.getFileName().toString()) && folder.getParent() != null) {
                Path sidecar = folder.getParent().resolve("Metadata").resolve(folder.relativize(absolute).toString() + ".metadata.properties.xml");
                return Files.isRegularFile(sidecar) ? sidecar : null;
            }
        }
        return null;
    }

    private List<String> familyArgs() {
        return Files.isRegularFile(config.ruleFamilies()) ? List.of("--rule-families", config.ruleFamilies().toString()) : List.of();
    }

    // ------------------------------------------------------------------ results

    /** The consolidated result of the latest assignment of the mode: every item with its lane and whether it is applied. */
    public JsonNode result(String titleId, String code, boolean dynamic) throws SQLException, IOException {
        ObjectNode target = requireTarget(titleId, code);
        String runId = runIdOf(target, dynamic);
        Path file = runId == null ? null : consolidatedFile(base(titleId, code, dynamic), code, runId);
        if (file == null || !Files.isRegularFile(file)) throw new NoSuchElementException("No " + (dynamic ? "Dynamic " : "") + "result yet for " + code);
        JsonNode result = mapper.readTree(file.toFile());
        if (!result.path("summary").has("byAgreement") && "ASSIGNED".equals(target.path("stage").asText())) {
            return withAgreement(titleId, code, target, runId, file, result, dynamic);
        }
        return result;
    }

    private static final List<String> SUMMARY_COUNTS = List.of("items", "applied", "notApplied", "unsure", "rejected", "duplicates", "otherNotApplied",
            "lowApplied", "differ", "markupApplied", "markupForReview", "suggestions", "inputCellsWithoutRule", "seconds", "promptTokens", "completionTokens");

    /**
     * One row per document of the title that has a result, from the summary of its consolidated file, its model time and its
     * model tokens, and the totals; the other documents are listed in {@code waiting}. Reads files and the run database
     * (read-only): no model call and no change to any document.
     */
    public ObjectNode resultsSummary(String titleId, boolean dynamic) throws SQLException, IOException {
        if (!Names.safe(titleId) || store.title(titleId) == null) throw new NoSuchElementException("Unknown title " + titleId);
        ArrayNode documents = mapper.createArrayNode();
        ArrayNode waiting = mapper.createArrayNode();
        Map<String, Long> totals = new java.util.LinkedHashMap<>();
        for (JsonNode t : store.targets(titleId)) {
            String code = t.path("code").asText();
            String runId = runIdOf((ObjectNode) t, dynamic);
            boolean assigned = dynamic ? "ASSIGNED".equals(t.path("dynamic").path("state").asText()) : "ASSIGNED".equals(t.path("stage").asText());
            Path file = assigned && runId != null ? consolidatedFile(base(titleId, code, dynamic), code, runId) : null;
            JsonNode summary = null;
            if (file != null && Files.isRegularFile(file)) {
                try {
                    summary = summaryOf(file);
                } catch (IOException e) {
                    summary = null;
                }
            }
            if (summary == null || !summary.isObject()) {
                String state = dynamic && t.path("dynamic").hasNonNull("state") ? t.path("dynamic").path("state").asText() : t.path("stage").asText();
                waiting.addObject().put("code", code).put("stage", assigned ? "result not readable" : state);
                continue;
            }
            ObjectNode row = summaryRow(summary);
            String finished = (dynamic ? t.path("dynamic") : t).path("updatedAt").asText(null);
            row.put("code", code);
            row.put("parentForm", t.path("parentForm").asText(null));
            row.put("runId", runId);
            row.put("finishedAt", finished);
            ObjectNode progress = RunProgress.read(config.runDb(), runId, mapper);
            Long seconds = RunProgress.elapsedSeconds(progress.path("passes"));
            if (seconds == null) row.putNull("seconds"); else row.put("seconds", seconds);
            long in = 0;
            long out = 0;
            for (JsonNode pass : progress.path("passes")) {
                in += pass.path("promptTokens").asLong();
                out += pass.path("completionTokens").asLong();
            }
            // No pass in the run database (gone, locked or unreadable) is no data, not zero tokens.
            if (progress.path("passes").isEmpty()) {
                row.putNull("promptTokens");
                row.putNull("completionTokens");
            } else {
                row.put("promptTokens", in);
                row.put("completionTokens", out);
            }
            documents.add(row);
            for (String key : SUMMARY_COUNTS) if (row.path(key).isNumber()) totals.merge(key, row.path(key).asLong(), Long::sum);
        }
        ObjectNode result = mapper.createObjectNode();
        result.set("documents", documents);
        result.set("waiting", waiting);
        ObjectNode sum = result.putObject("totals");
        totals.forEach(sum::put);
        return result;
    }

    /** The "summary" object of a consolidated file, read without building the (large) item list; null when there is none. */
    private JsonNode summaryOf(Path file) throws IOException {
        try (com.fasterxml.jackson.core.JsonParser p = mapper.getFactory().createParser(file.toFile())) {
            if (p.nextToken() != com.fasterxml.jackson.core.JsonToken.START_OBJECT) return null;
            while (p.nextToken() == com.fasterxml.jackson.core.JsonToken.FIELD_NAME) {
                String name = p.currentName();
                p.nextToken();
                if ("summary".equals(name)) return mapper.readTree(p);
                p.skipChildren();
            }
        }
        return null;
    }

    /** The counts of one result summary; the engine comparison is null for a result from before it existed. */
    private ObjectNode summaryRow(JsonNode s) {
        ObjectNode row = mapper.createObjectNode();
        int items = s.path("items").asInt();
        int applied = s.path("applied").asInt();
        int unsure = 0;
        int rejected = 0;
        int duplicates = 0;
        var reasons = s.path("notApplied").fields();
        while (reasons.hasNext()) {
            var reason = reasons.next();
            if (reason.getKey().endsWith(":UNCERTAIN")) unsure += reason.getValue().asInt();
            else if (reason.getKey().endsWith(":REJECT")) rejected += reason.getValue().asInt();
            else if (reason.getKey().endsWith(":DUPLICATE_PLACEMENT")) duplicates += reason.getValue().asInt();
        }
        row.put("items", items);
        row.put("applied", applied);
        row.put("notApplied", items - applied);
        row.put("unsure", unsure);
        row.put("rejected", rejected);
        row.put("duplicates", duplicates);
        row.put("otherNotApplied", items - applied - unsure - rejected - duplicates);
        row.put("lowApplied", s.path("lowConfidenceApplied").asInt());
        if (s.path("byAgreement").isObject()) row.put("differ", s.path("byAgreement").path("DISAGREE").asInt());
        else row.putNull("differ");
        row.put("markupApplied", s.path("markupControlsApplied").asInt());
        row.put("markupForReview", s.path("markupControlsForReview").asInt());
        JsonNode suggestions = s.path("suggestions");
        row.put("suggestions", suggestions.isNumber() ? suggestions.asInt() : suggestions.size());
        row.put("inputCellsWithoutRule", s.path("inputCellsWithoutRule").asInt());
        return row;
    }

    /** A result from before the engine comparison existed is consolidated again from the run database; no model call. */
    private JsonNode withAgreement(String titleId, String code, ObjectNode target, String runId, Path file, JsonNode old, boolean dynamic) {
        String key = tryAcquire(titleId, code);
        if (key == null) return old;
        try {
            Path work = base(titleId, code, dynamic);
            List<String> lines = new ArrayList<>();
            int exit = launcher.run(ToolRunner.command(config.assignerJar(), concat(List.of("consolidate", "--run-db", config.runDb().toString(),
                    "--run-id", runId, "--target", target.path("enrichedPath").asText(), "--out-dir", work.resolve("consolidated").toString()),
                    concat(mappingArgs(), markupArgs(storedMarkupConfidence(file))))), work, lines::add, () -> false);
            return exit == 0 ? mapper.readTree(file.toFile()) : old;
        } catch (Exception e) {
            return old;
        } finally {
            release(key);
        }
    }

    /** Writes the KC CMS import file for the latest assignment (a short, separate run of the assigner). */
    public Export export(String titleId, String code, boolean dynamic) throws Exception {
        ObjectNode target = requireTarget(titleId, code);
        requireAssigner();
        String runId = runIdOf(target, dynamic);
        String html = target.path("htmlPath").asText(null);
        boolean ready = dynamic ? "ASSIGNED".equals(target.path("dynamic").path("state").asText()) : "ASSIGNED".equals(target.path("stage").asText());
        if (runId == null || !ready) throw new IllegalStateException("Assign rules to " + code + (dynamic ? " with the Dynamic instructions" : "") + " first");
        if (html == null || !Files.isRegularFile(Path.of(html))) {
            throw new IllegalStateException("The clean HTML of " + code + " was not found in the package, or more than one file matches its code");
        }
        String key = acquire(titleId, code);
        try {
            Path work = base(titleId, code, dynamic);
            List<String> lines = new ArrayList<>();
            // The run keeps a copy of its KB source rules; the KB in use is only given so a run without one can store it.
            List<String> kbArgs = Files.isRegularFile(kbDb.get()) ? List.of("--kb-db", kbDb.get().toString()) : List.of();
            int exit = launcher.run(ToolRunner.command(config.assignerJar(), concat(concat(List.of("export-cms",
                    "--run-db", config.runDb().toString(), "--run-id", runId, "--html", html, "--out-dir", work.resolve("export").toString()),
                    kbArgs), concat(concat(mappingArgs(), siblingArgs(titleId)), markupArgs(storedMarkupConfidence(consolidatedFile(work, code, runId)))))), work, lines::add, () -> false);
            if (exit != 0) {
                throw new IllegalStateException("The export failed: " + (lines.isEmpty() ? "exit code " + exit : lines.get(lines.size() - 1)));
            }
            return exportOf(work, code, runId, Path.of(html).getFileName().toString());
        } finally {
            release(key);
        }
    }

    /** How far each model pass of the latest assignment has come; empty before a run, and never an error while the run writes. */
    public ObjectNode progress(String titleId, String code, boolean dynamic) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        String runId = runIdOf(target, dynamic);
        ObjectNode out = RunProgress.read(config.runDb(), runId, mapper);
        if (runId == null) return out;
        Path screening = base(titleId, code, dynamic).resolve("packets").resolve(runId).resolve("extension").resolve("extension-screening.json");
        try {
            if (Files.isRegularFile(screening)) out.set("extensionScreening", mapper.readTree(screening.toFile()));
        } catch (IOException ignored) {
            // A run from before the file existed, or one still being written, has no screening to show.
        }
        return out;
    }

    /** Every packet sent to the model in each pass of the latest assignment, with its tries; empty before a run. */
    public ObjectNode llmCalls(String titleId, String code, boolean dynamic) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        return LlmCallLog.list(config.runDb(), runIdOf(target, dynamic), mapper);
    }

    /** One packet of a pass (judge, extend, suggest or markup): the request, each try with its raw answer, and the final answer. */
    public ObjectNode llmCall(String titleId, String code, boolean dynamic, String pass, String chunk) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        String kind = passKind(pass);
        ObjectNode detail = LlmCallLog.detail(config.runDb(), runIdOf(target, dynamic), kind, Names.requireSafe(chunk, "The packet"), mapper);
        if (detail == null) throw new NoSuchElementException("No model call is recorded for " + pass + " packet " + chunk);
        return detail;
    }

    /** The system prompt of a pass of the latest assignment; for a run from before the call log it is rebuilt when it can be. */
    public ObjectNode llmSystemPrompt(String titleId, String code, boolean dynamic, String pass) throws SQLException, IOException {
        ObjectNode target = requireTarget(titleId, code);
        String kind = passKind(pass);
        String runId = runIdOf(target, dynamic);
        ObjectNode out = LlmCallLog.systemPrompt(config.runDb(), runId, kind, mapper);
        if (!out.has("jobId")) throw new NoSuchElementException("The " + pass + " pass has not run for " + code + " yet");
        boolean exact = out.hasNonNull("text");
        if (!exact) out.put("text", instructions.promptOfVersion(kind, out.path("promptVersion").asText(null)));
        out.put("exact", exact);
        return out;
    }

    private static String passKind(String pass) {
        String kind = LlmCallLog.PASSES.get(pass);
        if (kind == null) throw new NoSuchElementException("Unknown pass " + pass + " (judge, extend, suggest or markup)");
        return kind;
    }

    /** Where the result file and the CMS file of the latest assignment are, or will be; the names are the server's own. */
    public ObjectNode files(String titleId, String code, boolean dynamic) throws SQLException {
        ObjectNode target = requireTarget(titleId, code);
        ObjectNode out = mapper.createObjectNode();
        String runId = runIdOf(target, dynamic);
        if (runId == null) return out;
        Path work = base(titleId, code, dynamic);
        out.set("result", fileInfo(consolidatedFile(work, code, runId)));
        out.set("export", fileInfo(exportFile(work, code, runId, target)));
        return out;
    }

    /** Shows the result or the export of the latest assignment in the file manager; what is "result" or "export". */
    public void openFolder(String titleId, String code, String what, boolean dynamic) throws SQLException, IOException {
        ObjectNode target = requireTarget(titleId, code);
        String runId = runIdOf(target, dynamic);
        if (runId == null) throw new IllegalStateException("Assign rules to " + code + " first");
        Path work = base(titleId, code, dynamic);
        Path file = switch (what == null ? "" : what) {
            case "result" -> consolidatedFile(work, code, runId);
            case "export" -> exportFile(work, code, runId, target);
            default -> throw new IllegalArgumentException("what must be result or export");
        };
        if (Files.isRegularFile(file)) opener.open(file);
        else if (Files.isDirectory(file.getParent())) opener.open(file.getParent());
        else throw new IllegalStateException("There is no " + what + " for " + code + " yet");
    }

    private ObjectNode fileInfo(Path file) {
        ObjectNode info = mapper.createObjectNode();
        info.put("path", file.toString());
        info.put("folder", file.getParent().toString());
        info.put("exists", Files.isRegularFile(file));
        return info;
    }

    private Path exportFile(Path work, String code, String runId, ObjectNode target) {
        String html = target.path("htmlPath").asText(null);
        String name = html == null ? code + ".export-summary.json" : Path.of(html).getFileName().toString();
        return work.resolve("export").resolve(runId).resolve(name);
    }

    /** The exported file of the latest assignment of the mode; null when nothing was exported yet. */
    public Export latestExport(String titleId, String code, boolean dynamic) throws SQLException, IOException {
        ObjectNode target = requireTarget(titleId, code);
        String runId = runIdOf(target, dynamic);
        String html = target.path("htmlPath").asText(null);
        if (runId == null || html == null) return null;
        Export export = exportOf(base(titleId, code, dynamic), code, runId, Path.of(html).getFileName().toString());
        return Files.isRegularFile(export.file()) ? export : null;
    }

    private Export exportOf(Path work, String code, String runId, String fileName) throws IOException {
        Path dir = work.resolve("export").resolve(runId);
        Path summaryFile = dir.resolve(code + ".export-summary.json");
        ObjectNode summary = Files.isRegularFile(summaryFile) ? (ObjectNode) mapper.readTree(summaryFile.toFile()) : mapper.createObjectNode();
        return new Export(dir.resolve(fileName), fileName, summary);
    }

    // ------------------------------------------------------------------ helpers

    private ObjectNode requireTarget(String titleId, String code) throws SQLException {
        ObjectNode target = Names.safe(titleId) && Names.safe(code) ? store.target(titleId, code) : null;
        if (target == null) throw new NoSuchElementException("Unknown document " + code + " in title " + titleId);
        return target;
    }

    private void requireAssigner() {
        if (!Files.isRegularFile(config.assignerJar())) {
            throw new IllegalStateException("The assigner jar is missing: " + config.assignerJar() + " (build KB_Rules_Assigner)");
        }
    }

    private void requireKbAndAssigner() {
        requireAssigner();
        if (!Files.isRegularFile(kbDb.get())) throw new IllegalStateException("KB database not found: " + kbDb.get());
    }

    private Path workDir(String titleId, String code) {
        return config.workDir().resolve("titles").resolve(titleId).resolve("work").resolve(code);
    }

    private Path decisionFile(String titleId, String code) {
        return workDir(titleId, code).resolve(code + ".parent-decision.json");
    }

    private Path consolidatedFile(Path work, String code, String runId) {
        return work.resolve("consolidated").resolve(runId).resolve(code + ".consolidated.json");
    }

    /** The folder of a mode's runs of a document: the work folder itself for Static, its dynamic sub-folder for Dynamic. */
    private Path base(String titleId, String code, boolean dynamic) {
        return dynamic ? workDir(titleId, code).resolve("dynamic") : workDir(titleId, code);
    }

    private static String runIdOf(ObjectNode target, boolean dynamic) {
        return dynamic ? target.path("dynamic").path("runId").asText(null) : target.path("runId").asText(null);
    }

    /** The mode of a read request: dynamic (the default; every run now uses the active instructions) or static (a legacy result). */
    public static boolean isDynamic(String mode) {
        if (mode == null || mode.isEmpty() || "dynamic".equals(mode)) return true;
        if ("static".equals(mode)) return false;
        throw new IllegalArgumentException("mode must be static or dynamic");
    }

    /** A run always uses the active instructions; the removed Static mode is refused. */
    private static void requireInstructionRun(String mode) {
        if ("static".equals(mode)) throw new IllegalArgumentException("Static mode was removed: a run uses the active instructions of Manage Instructions");
        if (mode != null && !mode.isEmpty() && !"dynamic".equals(mode)) throw new IllegalArgumentException("mode must be dynamic");
    }

    private static java.util.Set<String> examplesOf(JsonNode body) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        JsonNode list = body.path("examples");
        if (list.isMissingNode() || list.isNull()) return out;
        if (!list.isArray()) throw new IllegalArgumentException("examples must be a list of rule ids");
        for (JsonNode id : list) {
            if (!id.isTextual() || !Names.safe(id.asText())) throw new IllegalArgumentException("examples must be a list of rule ids");
            out.add(id.asText());
        }
        return out;
    }

    /** True while any document has an action running (the KB in use must not change then). */
    public synchronized boolean anyBusy() {
        return !busy.isEmpty();
    }

    private synchronized boolean isBusy(String titleId, String code) {
        return busy.containsKey(titleId + "|" + code);
    }

    /** The job running for the document, or null when none is (an action is starting or nothing runs). */
    private synchronized String activeJob(String titleId, String code) {
        String id = busy.get(titleId + "|" + code);
        return id == null || id.isEmpty() ? null : id;
    }

    private String submit(String key, String kind, String title, JobRunner.JobTask task, Runnable onSkipped) throws SQLException {
        String id = runner.submit(kind, title, task, () -> {
            release(key);
            onSkipped.run();
        });
        synchronized (this) {
            if (busy.containsKey(key)) busy.put(key, id);
        }
        return id;
    }

    private synchronized String acquire(String titleId, String code) {
        String key = titleId + "|" + code;
        if (busy.containsKey(key)) throw new IllegalStateException("Another action is already running for " + code);
        busy.put(key, "");
        return key;
    }

    private synchronized void release(String key) {
        busy.remove(key);
    }

    /** Like acquire, but a document that is busy is skipped (null) instead of raising an error. */
    private synchronized String tryAcquire(String titleId, String code) {
        String key = titleId + "|" + code;
        if (busy.containsKey(key)) return null;
        busy.put(key, "");
        return key;
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }
}
