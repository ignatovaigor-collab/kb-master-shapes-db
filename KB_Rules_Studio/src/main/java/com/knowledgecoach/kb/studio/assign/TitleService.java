package com.knowledgecoach.kb.studio.assign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.jobs.JobRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

/**
 * Purpose: registers a title package (a folder of new documents) and prepares it: copy, processor run, target list.
 * Place: the first step of the Assign workspace; the processor turns the package into one enriched JSON per document.
 * Contract: the source folder is only read; the copy and the processor output live under work/titles/<id>/root.
 * Verification: TitleServiceTest.
 */
public final class TitleService {

    private static final java.util.regex.Pattern RULES_SCRIPT = java.util.regex.Pattern.compile("<script\\s+id=\"rules\"");

    private final StudioConfig config;
    private final TitleStore store;
    private final JobRunner runner;
    private final ToolRunner tools;
    private final ObjectMapper mapper;

    public TitleService(StudioConfig config, TitleStore store, JobRunner runner, ToolLauncher launcher, ObjectMapper mapper) {
        this.config = config;
        this.store = store;
        this.runner = runner;
        this.tools = new ToolRunner(launcher);
        this.mapper = mapper;
    }

    /** Folder of one title: root (the processor's layout) and work (per-target results). */
    public Path titleDir(String titleId) {
        return config.workDir().resolve("titles").resolve(titleId);
    }

    public synchronized ObjectNode register(String name, String sourcePath) throws SQLException {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 80 || cleanName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("The name needs 1 to 80 characters without control characters");
        }
        String id = Names.slug(cleanName);
        if (store.title(id) != null) throw new IllegalStateException("A title with the id " + id + " exists; use another name");
        Path source = Path.of(sourcePath == null ? "" : sourcePath.trim());
        if (!source.isAbsolute() || !Files.isDirectory(source)) throw new IllegalArgumentException("sourcePath must be an existing folder, as a full path");
        if (!Files.isDirectory(source.resolve("Html"))) throw new IllegalArgumentException("The folder must contain an Html folder with the documents");
        requireProcessor();
        store.createTitle(id, cleanName, source.toString());
        ObjectNode out = mapper.createObjectNode();
        out.put("titleId", id);
        out.put("jobId", submitPrepare(id, source));
        return out;
    }

    /** Runs the preparation again for a title that is READY or FAILED. */
    public synchronized String prepare(String titleId) throws SQLException {
        ObjectNode title = require(titleId);
        requireProcessor();
        for (JsonNode target : store.targets(titleId)) {
            if ("ASSIGNING".equals(target.path("stage").asText())) {
                throw new IllegalStateException("Rules are being assigned to " + target.path("code").asText() + "; wait for it before preparing again");
            }
        }
        if (!store.restartTitle(titleId)) throw new IllegalStateException("Title " + titleId + " is already being prepared");
        return submitPrepare(titleId, Path.of(title.path("sourcePath").asText()));
    }

    /**
     * Body: {confirm: "<title id>"}, needed once a document has a parent or a result.
     * Deletes the title's record and its work folder; the source folder and the run database are never touched.
     */
    public synchronized ObjectNode remove(String titleId, String confirm) throws SQLException, IOException {
        ObjectNode title = require(titleId);
        if ("PREPARING".equals(title.path("status").asText())) throw new IllegalStateException("Title " + titleId + " is being prepared; wait for it");
        int worked = 0;
        for (JsonNode target : store.targets(titleId)) {
            String stage = target.path("stage").asText();
            if ("ASSIGNING".equals(stage)) throw new IllegalStateException("Rules are being assigned to " + target.path("code").asText() + "; wait for it");
            if (!"NEW".equals(stage)) worked++;
        }
        if (worked > 0 && !titleId.equals(confirm)) {
            throw new IllegalArgumentException(worked + " document(s) have a parent or a result; type the title id " + titleId + " to confirm");
        }
        FileTools.deleteInside(config.workDir(), titleDir(titleId));
        store.deleteTitle(titleId);
        ObjectNode out = mapper.createObjectNode();
        out.put("removed", titleId);
        out.put("documentsWithResults", worked);
        return out;
    }

    public ArrayNode titles() throws SQLException {
        ArrayNode all = store.titles();
        for (JsonNode title : all) withWorkFolder((ObjectNode) title);
        return all;
    }

    public ObjectNode title(String titleId) throws SQLException {
        return withWorkFolder(require(titleId));
    }

    private ObjectNode withWorkFolder(ObjectNode title) {
        title.put("workFolder", titleDir(title.path("titleId").asText()).toString());
        return title;
    }

    public ArrayNode targets(String titleId) throws SQLException {
        require(titleId);
        return store.targets(titleId);
    }

    private ObjectNode require(String titleId) throws SQLException {
        ObjectNode title = Names.safe(titleId) ? store.title(titleId) : null;
        if (title == null) throw new NoSuchElementException("Unknown title " + titleId);
        return title;
    }

    private void requireProcessor() {
        if (!Files.isRegularFile(config.processorJar())) {
            throw new IllegalStateException("The processor jar is missing: " + config.processorJar() + " (build KB_InputPackageProcessor)");
        }
        if (!Files.isRegularFile(config.ruleCatalog())) {
            throw new IllegalStateException("The rule catalog is missing: " + config.ruleCatalog() + " (the processor reads the assigner's catalog)");
        }
    }

    private String submitPrepare(String id, Path source) throws SQLException {
        try {
            return submitPrepareJob(id, source);
        } catch (SQLException | RuntimeException e) {
            store.finishTitle(id, "FAILED", "The preparation could not be started", 0);
            throw e;
        }
    }

    private String submitPrepareJob(String id, Path source) throws SQLException {
        return runner.submit("prepare-title", "Prepare title " + id, context -> {
            try {
                int documents = prepareNow(context, id, source);
                store.finishTitle(id, "READY", null, documents);
                context.log("Ready: " + documents + " document(s)");
            } catch (JobRunner.JobCancelledException e) {
                store.finishTitle(id, "FAILED", "Cancelled", 0);
                throw e;
            } catch (Exception e) {
                store.finishTitle(id, "FAILED", e.getMessage() == null ? e.toString() : e.getMessage(), 0);
                throw e;
            }
        }, () -> {
            try {
                store.finishTitle(id, "FAILED", "Cancelled before it started", 0);
            } catch (SQLException ignored) {
                // The title stays PREPARING until the Studio restarts; nothing else depends on it.
            }
        });
    }

    private int prepareNow(JobRunner.JobContext context, String id, Path source) throws Exception {
        Path root = titleDir(id).resolve("root");
        Path input = root.resolve("KB_InputPackages").resolve(id + "_input");
        Path output = root.resolve("KB_OutputResults").resolve(id + "_output");
        deleteInside(config.workDir(), input);
        deleteInside(config.workDir(), output);
        context.log("Copying " + source + " (read only) into the work folder");
        FileTools.copyTree(source, input, context::log, context::checkCancelled);
        ensureRulesScripts(context, input.resolve("Html"));
        context.progress(1, 3, "Package copied");

        context.log("Running the input package processor");
        List<String> lines = new ArrayList<>();
        int code = tools.run(context, root, ToolRunner.command(config.processorJar(), "process", "--root", root.toString(),
                "--package", id, "--force", "--catalog", config.ruleCatalog().toString()), line -> {
                    context.log(line);
                    lines.add(line);
                });
        if (code != 0) throw new IllegalStateException(processorFailure(code, lines, output));
        context.progress(2, 3, "Documents processed");

        List<TitleStore.Target> targets = scan(output.resolve("Enriched"), input.resolve("Html"));
        if (targets.isEmpty()) throw new IllegalStateException("The processor produced no enriched documents; see the job log");
        store.replaceTargets(id, targets);
        context.progress(3, 3, targets.size() + " documents");
        return targets.size();
    }

    /** The processor's own FAILED line and the first blocking issues of its manifest, so the page can say why. */
    private String processorFailure(int code, List<String> lines, Path output) {
        String why = lines.stream().filter(l -> l.contains("FAILED")).reduce((a, b) -> b).map(String::trim).orElse("exit code " + code);
        try {
            Path manifest = output.resolve("source_manifest.json");
            if (Files.isRegularFile(manifest)) {
                List<String> issues = new ArrayList<>();
                for (JsonNode issue : mapper.readTree(manifest.toFile()).path("blockingIssues")) {
                    if (issues.size() == 3) break;
                    String text = issue.isTextual() ? issue.asText() : issue.toString();
                    issues.add(text.length() > 200 ? text.substring(0, 200) : text);
                }
                if (!issues.isEmpty()) why += " First issues: " + String.join(" | ", issues);
            }
        } catch (IOException ignored) {
            // The FAILED line alone still says what went wrong.
        }
        return "The processor failed: " + why;
    }

    /** Enriched files are named <code>_enriched.json; the clean HTML is the Html file that starts with the code. */
    static List<TitleStore.Target> scan(Path enriched, Path html) throws IOException {
        List<Path> htmlFiles = new ArrayList<>();
        if (Files.isDirectory(html)) {
            try (Stream<Path> walk = Files.walk(html)) {
                walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html"))
                        .sorted(Comparator.comparing(Path::toString)).forEach(htmlFiles::add);
            }
        }
        List<TitleStore.Target> targets = new ArrayList<>();
        if (!Files.isDirectory(enriched)) return targets;
        try (Stream<Path> walk = Files.walk(enriched)) {
            for (Path file : walk.filter(p -> p.getFileName().toString().endsWith("_enriched.json")).sorted().toList()) {
                String name = file.getFileName().toString();
                String code = name.substring(0, name.length() - "_enriched.json".length());
                if (!Names.safe(code)) continue;
                targets.add(new TitleStore.Target(code, file.toString(), htmlOf(code, htmlFiles)));
            }
        }
        return targets;
    }

    /** The one Html file that starts with the code; none, or null when two files qualify, so no export picks one by guess. */
    private static String htmlOf(String code, List<Path> htmlFiles) {
        String found = null;
        for (Path file : htmlFiles) {
            String name = file.getFileName().toString();
            if (name.regionMatches(true, 0, code, 0, code.length())
                    && (name.length() == code.length() || !Character.isLetterOrDigit(name.charAt(code.length())))) {
                if (found != null) return null;
                found = file.toString();
            }
        }
        return found;
    }

    /**
     * The processor refuses an HTML file with no rules script, but a new document may have none. The copy gets an empty one
     * (the bytes are kept as they are, only the script is added); the source folder is not touched.
     */
    static void ensureRulesScripts(JobRunner.JobContext context, Path html) throws IOException {
        if (!Files.isDirectory(html)) return;
        List<Path> files;
        try (Stream<Path> walk = Files.walk(html)) {
            files = walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html")).toList();
        }
        for (Path file : files) {
            String text = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1);
            if (RULES_SCRIPT.matcher(text).find()) continue;
            int body = text.lastIndexOf("</body>");
            String element = "<script id=\"rules\" type=\"application/json\">[]</script>";
            String patched = body < 0 ? text + element : text.substring(0, body) + element + text.substring(body);
            Files.write(file, patched.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            context.log("Added an empty rules script to " + file.getFileName() + " (the processor requires one)");
        }
    }

    static void deleteInside(Path base, Path folder) throws IOException {
        FileTools.deleteInside(base, folder);
    }
}
