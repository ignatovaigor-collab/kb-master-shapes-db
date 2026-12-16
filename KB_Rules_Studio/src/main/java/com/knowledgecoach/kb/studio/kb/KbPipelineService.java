package com.knowledgecoach.kb.studio.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.FileTools;
import com.knowledgecoach.kb.studio.assign.Names;
import com.knowledgecoach.kb.studio.assign.ToolLauncher;
import com.knowledgecoach.kb.studio.assign.ToolRunner;
import com.knowledgecoach.kb.studio.jobs.JobRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purpose: makes a new KB build from the packages: processor, shapes (twice), verify, validate, then check and publish.
 * Place: the Knowledge Base workspace; it starts the processor and shapes jars as jobs and keeps each step's result.
 * Contract: work stays in the Studio's folder; one KB job at a time; publishing needs an approval and the typed id.
 * Verification: KbFlowTest.
 */
public final class KbPipelineService {

    static final List<String> AUTO = List.of("PROCESS", "SHAPES", "REBUILD", "VERIFY", "VALIDATE");
    private static final List<String> ALL = List.of("PROCESS", "SHAPES", "REBUILD", "VERIFY", "VALIDATE", "CHECK", "PUBLISH");
    private static final Map<String, String> STEP_TITLE = Map.of("PROCESS", "Process the input packages", "SHAPES", "Build the reference database",
            "REBUILD", "Build it again (second database)", "VERIFY", "Compare the two databases", "VALIDATE", "Validate the build",
            "CHECK", "Check that it can be published", "PUBLISH", "Publish");
    private static final Map<String, String> REPORTS = Map.of("completeness", "completeness_report.md",
            "rebuild", "deterministic_rebuild_report.md", "publication", "publication_validation_report.md");
    private static final String PUBLISHER = "com.knowledgecoach.kb.shapes.ReferenceBuildPublisher";
    private static final Pattern PUBLISHABLE = Pattern.compile("publishable:\\s+(true|false)");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final int REPORT_LIMIT = 200_000;

    private final StudioConfig config;
    private final KbStore store;
    private final JobRunner runner;
    private final ToolRunner tools;
    private final ObjectMapper mapper;
    private final KbSelection selection;
    private final BooleanSupplier assignBusy;
    private final KbPackages packages;
    private String running;

    public KbPipelineService(StudioConfig config, KbStore store, JobRunner runner, ToolLauncher launcher, ObjectMapper mapper,
            KbSelection selection, BooleanSupplier assignBusy) {
        this.config = config;
        this.store = store;
        this.runner = runner;
        this.tools = new ToolRunner(launcher);
        this.mapper = mapper;
        this.selection = selection;
        this.assignBusy = assignBusy;
        this.packages = new KbPackages(config, mapper, this::busy);
    }

    public KbPackages packages() {
        return packages;
    }

    // ------------------------------------------------------------------ reading

    public ArrayNode pipelines() throws SQLException {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode p : store.pipelines()) {
            ObjectNode node = ((ObjectNode) p).deepCopy();
            decorate(node, store.steps(p.path("pipelineId").asText()), false);
            out.add(node);
        }
        return out;
    }

    public ObjectNode pipeline(String id) throws SQLException, IOException {
        ObjectNode node = require(id).deepCopy();
        ObjectNode steps = store.steps(id);
        decorate(node, steps, true);
        node.set("steps", steps);
        if (!node.path("busy").asBoolean() && "DONE".equals(steps.path("VALIDATE").path("status").asText())) {
            node.set("database", database(id));
        }
        return node;
    }

    private void decorate(ObjectNode node, ObjectNode steps, boolean detail) throws SQLException {
        String id = node.path("pipelineId").asText();
        String active = activeFor(id);
        node.put("busy", active != null);
        node.put("selected", id.equals(selection.pipelineId()) || selection.get().equals(config.pipelineDb(id)));
        node.put("selectable", active == null && "DONE".equals(status(steps, "VALIDATE")) && Files.isRegularFile(config.pipelineDb(id)));
        node.put("startup", config.kbDb().equals(config.pipelineDb(id)));
        String failed = ALL.stream().filter(s -> "FAILED".equals(steps.path(s).path("status").asText())).findFirst().orElse(null);
        node.put("failedStep", failed);
        node.put("state", state(active != null, steps, failed));
        node.put("next", active != null ? null : next(steps));
        if (active != null) node.put("jobId", ALL.stream().filter(s -> "RUNNING".equals(steps.path(s).path("status").asText()))
                .map(s -> steps.path(s).path("jobId").asText()).findFirst().orElse(null));
        if (!detail) return;
        node.set("evidence", evidence(id));
        node.set("bundleKeys", bundleKeys(id));
        ArrayNode reports = node.putArray("reports");
        for (Map.Entry<String, String> r : REPORTS.entrySet()) {
            if (Files.isRegularFile(validationDir(id).resolve(r.getValue()))) reports.add(r.getKey());
        }
    }

    private static String status(ObjectNode steps, String step) {
        return steps.path(step).path("status").asText("");
    }

    private static String state(boolean busy, ObjectNode steps, String failed) {
        if (busy) return "RUNNING";
        if ("DONE".equals(status(steps, "PUBLISH"))) return "PUBLISHED";
        if ("DONE".equals(status(steps, "CHECK"))) return "READY";
        if (failed != null) return "FAILED";
        return AUTO.stream().allMatch(s -> "DONE".equals(status(steps, s))) ? "VALIDATED" : "NEW";
    }

    /** What the user can do next: run (or continue) the build, approve, or publish; null when nothing is left. */
    private static String next(ObjectNode steps) {
        if (!AUTO.stream().allMatch(s -> "DONE".equals(status(steps, s)))) return "run";
        if ("DONE".equals(status(steps, "PUBLISH"))) return null;
        return "DONE".equals(status(steps, "CHECK")) ? "publish" : "approve";
    }

    private ObjectNode evidence(String id) throws SQLException {
        ObjectNode out = mapper.createObjectNode();
        JsonNode completeness = manifest(config.kbProcessorRoot().resolve("KB_OutputResults").resolve("staging").resolve(id)
                .resolve("validation").resolve("completeness_manifest.json"));
        if (completeness != null) {
            ObjectNode n = out.putObject("process");
            n.put("status", completeness.path("status").asText());
            n.put("documents", completeness.path("documentsAudited").asInt());
            n.put("rules", completeness.path("actualGroundTruthRules").asInt());
            n.put("unresolvedReferences", completeness.path("unresolvedObjectReferences").asInt());
            n.put("errors", completeness.path("errors").size());
        }
        JsonNode rebuild = manifest(validationDir(id).resolve("deterministic_rebuild_manifest.json"));
        if (rebuild != null) {
            ObjectNode n = out.putObject("verify");
            n.put("status", rebuild.path("status").asText());
            n.put("tables", rebuild.path("tablesCompared").asInt());
            n.put("rows", rebuild.path("rowsCompared").asLong());
            n.put("mismatches", rebuild.path("mismatches").size());
        }
        JsonNode validation = manifest(validationDir(id).resolve("publication_validation_manifest.json"));
        if (validation != null) {
            ObjectNode n = out.putObject("validate");
            n.put("status", validation.path("status").asText());
            n.put("checks", validation.path("checks").size());
            n.put("priorValidations", validation.path("priorPassedValidations").asInt());
            n.put("unresolvedReferences", validation.path("unresolvedReferences").asInt());
            n.put("transferBundles", validation.path("completeTransferBundleKeys").size());
        }
        return out;
    }

    private ArrayNode bundleKeys(String id) {
        JsonNode template = manifest(validationDir(id).resolve("human_signoff_template.json"));
        return template != null && template.path("approvedBundleKeys").isArray() ? (ArrayNode) template.path("approvedBundleKeys") : mapper.createArrayNode();
    }

    private JsonNode manifest(Path file) {
        try {
            return Files.isRegularFile(file) ? mapper.readTree(file.toFile()) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private ObjectNode database(String id) {
        Path file = config.pipelineDb(id);
        ObjectNode out = mapper.createObjectNode();
        out.put("file", file.toString());
        out.put("found", Files.isRegularFile(file));
        if (!Files.isRegularFile(file)) return out;
        try {
            out.put("megabytes", Files.size(file) / (1024 * 1024));
            ArrayNode builds = out.putArray("builds");
            for (KbDatabase.BuildInfo b : KbDatabase.open(file).builds()) {
                ObjectNode n = builds.addObject();
                n.put("buildId", b.buildId());
                n.put("status", b.status());
                n.put("active", b.active());
                n.put("usable", b.usable());
            }
        } catch (Exception e) {
            out.put("error", message(e));
        }
        return out;
    }

    /** One of the three validation reports as text (cut at 200,000 characters). */
    public ObjectNode report(String id, String key) throws SQLException, IOException {
        require(id);
        String name = REPORTS.get(key);
        Path file = name == null ? null : validationDir(id).resolve(name);
        if (file == null || !Files.isRegularFile(file)) throw new NoSuchElementException("No such report: " + key);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        ObjectNode out = mapper.createObjectNode();
        out.put("name", name);
        out.put("truncated", text.length() > REPORT_LIMIT);
        out.put("text", text.length() > REPORT_LIMIT ? text.substring(0, REPORT_LIMIT) : text);
        return out;
    }

    // ------------------------------------------------------------------ build

    /** Records a new pipeline for the packages now in the root and starts its build steps. */
    public ObjectNode create(String label) throws SQLException, IOException {
        requireJars();
        requireCatalog();
        String clean = label == null ? "" : label.trim();
        if (clean.length() > 80 || clean.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("The label needs at most 80 characters without control characters");
        ArrayNode names = packageNames();
        if (names.isEmpty()) throw new IllegalStateException("Add at least one input package first");
        String id = "kb-" + LocalDateTime.now(ZoneOffset.UTC).format(STAMP);
        synchronized (this) {
            if (store.pipeline(id) != null) throw new IllegalStateException("A build was just made; wait a second and try again");
            acquire(id);
            try {
                store.create(id, clean.isEmpty() ? id : clean, names);
                String job = startBuild(id, AUTO);
                return mapper.createObjectNode().put("pipelineId", id).put("jobId", job);
            } catch (SQLException | RuntimeException e) {
                store.delete(id);
                release(id);
                throw e;
            }
        }
    }

    /** Continues a build from its first step that is not done (after a failure or a stop). */
    public synchronized String run(String id) throws SQLException {
        requireJars();
        requireCatalog();
        require(id);
        ObjectNode steps = store.steps(id);
        int first = 0;
        while (first < AUTO.size() && "DONE".equals(status(steps, AUTO.get(first)))) first++;
        if (first == AUTO.size()) throw new IllegalStateException("All build steps of " + id + " are done; approve it, then publish it");
        acquire(id);
        return startBuild(id, AUTO.subList(first, AUTO.size()));
    }

    private String startBuild(String id, List<String> todo) throws SQLException {
        return start(id, "kb-build", "Build KB " + id, context -> {
            for (int i = 0; i < todo.size(); i++) {
                context.checkCancelled();
                context.progress(i, todo.size(), STEP_TITLE.get(todo.get(i)));
                runStep(context, id, todo.get(i));
            }
            context.progress(todo.size(), todo.size(), "Done");
        });
    }

    private void runStep(JobRunner.JobContext context, String id, String step) throws Exception {
        store.startStep(id, step, context.jobId());
        context.log("== " + STEP_TITLE.get(step));
        try {
            prepareStep(id, step);
            int exit = tools.run(context, config.pipelineDir(id), command(step, id));
            if (exit != 0) throw new IllegalStateException(STEP_TITLE.get(step) + " failed with exit code " + exit + "; see the job log");
            checkStep(id, step);
            store.finishStep(id, step, "DONE", null);
        } catch (JobRunner.JobCancelledException e) {
            store.finishStep(id, step, "FAILED", "Cancelled");
            throw e;
        } catch (Exception e) {
            store.finishStep(id, step, "FAILED", message(e));
            throw e;
        }
    }

    /** A step that failed halfway leaves files its tool refuses to overwrite, so the step's own folder is cleared first. */
    private void prepareStep(String id, String step) throws IOException, SQLException {
        switch (step) {
            case "PROCESS" -> {
                ArrayNode names = packageNames();
                if (names.isEmpty()) throw new IllegalStateException("There are no input packages");
                store.setPackages(id, names);
                FileTools.deleteInside(config.kbRoot(), inputBuild(id));
            }
            case "SHAPES" -> FileTools.deleteInside(config.kbRoot(), config.pipelineDir(id).resolve("work"));
            case "REBUILD" -> FileTools.deleteInside(config.kbRoot(), config.pipelineDir(id).resolve("rebuild"));
            default -> { }
        }
    }

    /** The tools exit 0 even when a check fails inside them, so the result files are read too. */
    private void checkStep(String id, String step) {
        switch (step) {
            case "PROCESS" -> require(Files.isRegularFile(inputBuild(id).resolve("source_manifest.json")), "The processor made no build; see the job log");
            case "SHAPES" -> require(Files.isRegularFile(config.pipelineDb(id)), "No database was made; see the job log");
            case "REBUILD" -> require(Files.isRegularFile(config.pipelineDir(id).resolve("rebuild").resolve("kc_reference.db")), "No second database was made; see the job log");
            case "VERIFY" -> require("DETERMINISTIC_REBUILD_MATCH".equals(textOf(validationDir(id).resolve("deterministic_rebuild_manifest.json"), "status")),
                    "The two databases are not the same; see the rebuild report");
            case "VALIDATE" -> require("PUBLICATION_VALIDATION_PASSED".equals(textOf(validationDir(id).resolve("publication_validation_manifest.json"), "status")),
                    "The validation did not pass; see the validation report");
            default -> { }
        }
    }

    private String textOf(Path file, String field) {
        JsonNode node = manifest(file);
        return node == null ? null : node.path(field).asText(null);
    }

    private List<String> command(String step, String id) {
        Path base = config.pipelineDir(id);
        String root = config.shapesHome().toString();
        return switch (step) {
            case "PROCESS" -> ToolRunner.command(config.processorJar(), "all", "--root", config.kbProcessorRoot().toString(), "--build-id", id, "--force",
                    "--catalog", config.ruleCatalog().toString());
            case "SHAPES" -> ToolRunner.command(config.shapesJar(), "all", "--root", root, "--work", base.resolve("work").toString(),
                    "--build-dir", inputBuild(id).toString(), "--catalog", config.ruleCatalog().toString());
            case "REBUILD" -> ToolRunner.command(config.shapesJar(), "all", "--root", root, "--work", base.resolve("rebuild").toString(),
                    "--build-dir", inputBuild(id).toString(), "--catalog", config.ruleCatalog().toString());
            case "VERIFY" -> ToolRunner.command(config.shapesJar(), "verify", "--root", root, "--work", base.resolve("work").toString(),
                    "--build", id, "--rebuild-db", base.resolve("rebuild").resolve("kc_reference.db").toString());
            case "VALIDATE" -> ToolRunner.command(config.shapesJar(), "validate", "--root", root, "--work", base.resolve("work").toString(), "--build", id);
            case "CHECK" -> ToolRunner.command(config.shapesJar(), "publish-check", "--root", root, "--work", base.resolve("work").toString(),
                    "--build", id, "--approval", approvalFile(id).toString());
            default -> throw new IllegalArgumentException("No command for " + step);
        };
    }

    // ------------------------------------------------------------------ approve and publish

    /** Body: {reviewer, reviewOnlyDisposition, conflictSampleDisposition}. Records the approval, then checks readiness in a job. */
    public synchronized String approve(String id, JsonNode body) throws SQLException, IOException {
        requireJars();
        require(id);
        ObjectNode steps = store.steps(id);
        if (!AUTO.stream().allMatch(s -> "DONE".equals(status(steps, s)))) throw new IllegalStateException("Finish the build steps of " + id + " first");
        if ("DONE".equals(status(steps, "PUBLISH"))) throw new IllegalStateException(id + " is already published");
        String reviewer = Names.text(body, "reviewer", 100);
        String reviewOnly = Names.text(body, "reviewOnlyDisposition", 1_000);
        String conflict = Names.text(body, "conflictSampleDisposition", 1_000);
        Path template = validationDir(id).resolve("human_signoff_template.json");
        if (!Files.isRegularFile(template)) throw new IllegalStateException("The sign-off template is missing; run the validation again");
        ObjectNode approval = (ObjectNode) mapper.readTree(template.toFile());
        if (!id.equals(approval.path("buildId").asText())) throw new IllegalStateException("The sign-off template belongs to another build");
        acquire(id);
        try {
            approval.put("decision", "APPROVED");
            approval.put("reviewer", reviewer);
            approval.put("reviewedAt", Instant.now().toString());
            approval.put("reviewOnlyDisposition", reviewOnly);
            approval.put("conflictSampleDisposition", conflict);
            Files.createDirectories(approvalFile(id).getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(approvalFile(id).toFile(), approval);
        } catch (IOException | RuntimeException e) {
            release(id);
            throw e;
        }
        return start(id, "kb-check", "Check publishing of " + id, context -> check(context, id));
    }

    private void check(JobRunner.JobContext context, String id) throws Exception {
        store.startStep(id, "CHECK", context.jobId());
        List<String> lines = new ArrayList<>();
        try {
            int exit = tools.run(context, config.pipelineDir(id), command("CHECK", id), line -> {
                context.log(line);
                lines.add(line);
            });
            Matcher m = null;
            for (String line : lines) {
                Matcher candidate = PUBLISHABLE.matcher(line);
                if (candidate.find()) m = candidate;
            }
            if (exit != 0 || m == null || !"true".equals(m.group(1))) {
                throw new IllegalStateException("Not ready to publish: " + readiness(lines));
            }
            store.finishStep(id, "CHECK", "DONE", null);
        } catch (JobRunner.JobCancelledException e) {
            store.finishStep(id, "CHECK", "FAILED", "Cancelled");
            throw e;
        } catch (Exception e) {
            store.finishStep(id, "CHECK", "FAILED", message(e));
            throw e;
        }
    }

    private static String readiness(List<String> lines) {
        List<String> facts = lines.stream().filter(l -> l.contains(":") && (l.contains("build state") || l.contains("approval") || l.contains("hash binding")
                || l.contains("publication gates") || l.contains("publishable"))).map(String::trim).toList();
        return facts.isEmpty() ? "see the job log" : String.join("; ", facts);
    }

    /** Body: {confirm: "<pipeline id>"}. Makes the build PUBLISHED in its own database; needs a passed check. */
    public synchronized String publish(String id, JsonNode body) throws SQLException {
        requireJars();
        require(id);
        ObjectNode steps = store.steps(id);
        if (!"DONE".equals(status(steps, "CHECK"))) throw new IllegalStateException("Approve " + id + " and pass the readiness check first");
        if ("DONE".equals(status(steps, "PUBLISH"))) throw new IllegalStateException(id + " is already published");
        if (!id.equals(body.path("confirm").asText(null))) throw new IllegalArgumentException("Type the build id " + id + " to confirm the publication");
        if (assignBusy.getAsBoolean()) throw new IllegalStateException("Rules are being assigned; wait for it before publishing");
        acquire(id);
        return start(id, "kb-publish", "Publish " + id, context -> {
            store.startStep(id, "PUBLISH", context.jobId());
            try {
                int exit = tools.run(context, config.pipelineDir(id), ToolRunner.classCommand(config.shapesJar(), PUBLISHER,
                        List.of("--db", config.pipelineDb(id).toString(), "--build", id, "--approval", approvalFile(id).toString(), "--publish")));
                if (exit != 0 && !isPublished(id)) throw new IllegalStateException("The publication failed with exit code " + exit + "; see the job log");
                if (!isPublished(id)) throw new IllegalStateException("The database does not show " + id + " as published");
                // The publisher commits before it writes its receipt file, so a late failure can leave the build published.
                store.finishStep(id, "PUBLISH", "DONE", exit == 0 ? null : "Published, but the tool exited with code " + exit + "; see the job log");
            } catch (JobRunner.JobCancelledException e) {
                store.finishStep(id, "PUBLISH", "FAILED", "Cancelled");
                throw e;
            } catch (Exception e) {
                store.finishStep(id, "PUBLISH", "FAILED", message(e));
                throw e;
            }
        });
    }

    private boolean isPublished(String id) {
        try {
            return KbDatabase.open(config.pipelineDb(id)).builds().stream()
                    .anyMatch(b -> b.buildId().equals(id) && "PUBLISHED".equals(b.status()) && b.active());
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ selection and cleanup

    public ObjectNode selection() {
        ObjectNode out = mapper.createObjectNode();
        out.put("pipelineId", selection.pipelineId());
        out.put("kbDb", selection.get().toString());
        out.put("startupKbDb", config.kbDb().toString());
        return out;
    }

    /** Body: {pipelineId: "kb-..."} to read rules from a pipeline's database, or {startup: true} for the start-up database. */
    public synchronized ObjectNode select(JsonNode body) throws SQLException {
        if (assignBusy.getAsBoolean()) throw new IllegalStateException("Rules are being assigned; wait for it before changing the KB");
        if (body.path("startup").asBoolean(false)) {
            selection.select(null);
            return selection();
        }
        String id = body.path("pipelineId").asText(null);
        if (id == null || !Names.safe(id)) throw new IllegalArgumentException("Give pipelineId or startup");
        require(id);
        if (activeFor(id) != null) throw new IllegalStateException(id + " is being built");
        if (!"DONE".equals(status(store.steps(id), "VALIDATE")) || !Files.isRegularFile(config.pipelineDb(id))) {
            throw new IllegalStateException(id + " has no validated database yet");
        }
        try {
            if (KbDatabase.open(config.pipelineDb(id)).builds().stream().noneMatch(KbDatabase.BuildInfo::usable)) {
                throw new IllegalStateException(id + " has no build that can be used");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("The database of " + id + " cannot be opened: " + message(e));
        }
        selection.select(id);
        return selection();
    }

    /** Deletes the files of a build made here (and its record); the start-up KB and the KB in use are never touched. */
    public synchronized void delete(String id) throws SQLException, IOException {
        require(id);
        if (busy()) throw new IllegalStateException("A Knowledge Base job is running; wait for it before deleting");
        if (id.equals(selection.pipelineId()) || selection.get().equals(config.pipelineDb(id)) || config.kbDb().equals(config.pipelineDb(id))) {
            throw new IllegalStateException(id + " is the KB in use or the start-up KB; choose another KB first");
        }
        FileTools.deleteInside(config.kbRoot(), config.pipelineDir(id));
        FileTools.deleteInside(config.kbRoot(), inputBuild(id));
        store.delete(id);
    }

    // ------------------------------------------------------------------ helpers

    private ObjectNode require(String id) throws SQLException {
        ObjectNode pipeline = Names.safe(id) ? store.pipeline(id) : null;
        if (pipeline == null) throw new NoSuchElementException("Unknown KB build " + id);
        return pipeline;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private void requireCatalog() {
        if (!Files.isRegularFile(config.ruleCatalog())) {
            throw new IllegalStateException("The rule catalog is missing: " + config.ruleCatalog() + " (the build needs the same catalog the assigner uses)");
        }
    }

    private void requireJars() {
        for (Path jar : List.of(config.processorJar(), config.shapesJar())) {
            if (!Files.isRegularFile(jar)) throw new IllegalStateException("A jar is missing: " + jar + " (build that module first)");
        }
        if (!Files.isDirectory(config.shapesHome().resolve("KB_Config"))) {
            throw new IllegalStateException("The shapes module has no KB_Config folder: " + config.shapesHome());
        }
    }

    private ArrayNode packageNames() throws IOException {
        ArrayNode out = mapper.createArrayNode();
        packages.names().forEach(out::add);
        return out;
    }

    private Path inputBuild(String id) {
        return config.kbProcessorRoot().resolve("KB_OutputResults").resolve("staging").resolve(id);
    }

    private Path validationDir(String id) {
        return config.pipelineDir(id).resolve("work").resolve("staging").resolve(id).resolve("validation");
    }

    private Path approvalFile(String id) {
        return config.pipelineDir(id).resolve("approval").resolve("approval.json");
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private synchronized void acquire(String id) {
        if (running != null) throw new IllegalStateException("A Knowledge Base job is running (" + running + "); wait for it");
        running = id;
    }

    private synchronized void release(String id) {
        if (id.equals(running)) running = null;
    }

    private synchronized boolean busy() {
        return running != null;
    }

    private synchronized String activeFor(String id) {
        return id.equals(running) ? id : null;
    }

    /** Submits the task with the slot already taken; the slot is given back when the job ends or cannot be submitted. */
    private String start(String id, String kind, String title, JobRunner.JobTask task) throws SQLException {
        try {
            return runner.submit(kind, title, context -> {
                try {
                    task.run(context);
                } finally {
                    release(id);
                }
            }, () -> release(id));
        } catch (SQLException | RuntimeException e) {
            release(id);
            throw e;
        }
    }
}
