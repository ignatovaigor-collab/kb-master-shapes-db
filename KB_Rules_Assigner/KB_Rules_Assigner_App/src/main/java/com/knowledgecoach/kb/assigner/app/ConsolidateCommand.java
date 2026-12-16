package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.ruleconsolidator.Consolidator;
import com.knowledgecoach.kb.assigner.ruleconsolidator.DecisionReader;
import com.knowledgecoach.kb.assigner.ruleconsolidator.RuleNameMapping;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SourceControls;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SourceRules;
import com.knowledgecoach.kb.assigner.rulematcher.packet.EngineTargets;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Set;

/**
 * Purpose: merges the pass 1, 2 and 4 decisions of a run into one consolidated result file with review lanes.
 * Place: reads the run database; with --kb-db it also stores the KB source rules and the copied KB drop-downs there.
 * Contract: pass 2 is applied only at HIGH and markup controls at --markup-controls-confidence; nothing else changes.
 * Verification: ConsolidateCommandTest.
 */
final class ConsolidateCommand {

    static final String DEFAULT_OUT_DIR = "KB_Rules_Work/consolidated";
    static final String DEFAULT_RULE_MAPPING = "KB_Config/rule_mapping.json";
    private static final java.util.regex.Pattern SAFE_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    static final Set<String> VALUE_OPTIONS = Set.of("--run-db", "--run-id", "--placement-job", "--extension-job", "--suggestion-job",
            "--rule-mapping", "--extension-confidence", "--markup-controls-confidence", "--out-dir", "--kb-db", "--target");

    private ConsolidateCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode result = consolidate(options, mapper);
        Path dir = outputDir(options, result);
        Files.createDirectories(dir);
        Path file = dir.resolve(result.path("documentCode").asText() + ".consolidated.json");
        Files.writeString(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        print(result, file, out);
        if (options.get("--kb-db") != null) {
            SourceRules.capture(RunDatabase.open(runDbFile(options)), KbDatabase.open(Path.of(options.get("--kb-db"))), mapper, result);
            SourceControls.capture(RunDatabase.open(runDbFile(options)), KbDatabase.open(Path.of(options.get("--kb-db"))), mapper, result);
            out.println("Stored the KB source rules of the applied items in the run database");
        }
        return 0;
    }

    static Path runDbFile(Options options) {
        return Path.of(options.get("--run-db") == null ? JudgeCommand.DEFAULT_RUN_DB : options.get("--run-db"));
    }

    /** <out-dir>/<run id>; run id and document code become file names, so anything but plain name characters is refused. */
    static Path outputDir(Options options, JsonNode result) {
        String runId = result.path("runId").asText();
        String code = result.path("documentCode").asText();
        if (!SAFE_NAME.matcher(runId).matches() || !SAFE_NAME.matcher(code).matches()) {
            throw new IllegalArgumentException("Run id and document code may only use letters, digits, '.', '_' and '-': " + runId + " / " + code);
        }
        return Path.of(options.get("--out-dir") == null ? DEFAULT_OUT_DIR : options.get("--out-dir")).resolve(runId);
    }

    /** Shared with export-cms, which needs the same result in memory. */
    static ObjectNode consolidate(Options options, ObjectMapper mapper) throws Exception {
        return consolidate(options, mapper, true);
    }

    /** withEngine false leaves the engine comparison out even when --target is given (the markup command only needs the items). */
    static ObjectNode consolidate(Options options, ObjectMapper mapper, boolean withEngine) throws Exception {
        Path runDbFile = runDbFile(options);
        if (!Files.isRegularFile(runDbFile)) throw new IllegalArgumentException("Run database not found: " + runDbFile);
        Path mappingFile = options.get("--rule-mapping") != null ? Path.of(options.get("--rule-mapping"))
                : Files.isRegularFile(Path.of(DEFAULT_RULE_MAPPING)) ? Path.of(DEFAULT_RULE_MAPPING) : null;
        RuleNameMapping mapping = RuleNameMapping.load(mappingFile, mapper);
        Consolidator.Policy policy = new Consolidator.Policy(options.get("--extension-confidence") == null ? "HIGH" : options.get("--extension-confidence"),
                options.get("--markup-controls-confidence") == null ? "HIGH" : options.get("--markup-controls-confidence"));
        RunDatabase database = RunDatabase.open(runDbFile);
        Consolidator consolidator = new Consolidator(new DecisionReader(database, mapper), mapper, mapping, policy);
        if (withEngine && options.get("--target") != null) {
            Path target = Path.of(options.get("--target"));
            if (!Files.isRegularFile(target)) throw new IllegalArgumentException("Target file not found: " + target);
            try (Connection run = database.connect()) {
                consolidator.withEngine(EngineTargets.read(run, options.required("--run-id"), target, mapper));
            }
        }
        return consolidator.consolidate(options.required("--run-id"), options.get("--placement-job"), options.get("--extension-job"),
                options.get("--suggestion-job"));
    }

    static void print(JsonNode result, Path file, PrintStream out) {
        JsonNode s = result.path("summary");
        out.println("Run " + result.path("runId").asText() + ": " + result.path("documentCode").asText() + ", placement job "
                + result.path("placementJobId").asText() + ", extension job " + result.path("extensionJobId").asText("none"));
        out.println("Items " + s.path("items").asInt() + ", applied " + s.path("applied").asInt() + " " + s.path("appliedByPass"));
        out.println("Lanes " + s.path("byLane"));
        out.println("Suggestions " + s.path("suggestions").asInt() + " (advisory, never applied), suggestion job "
                + result.path("suggestionJobId").asText("none"));
        if (s.has("byAgreement")) out.println("Agreement with the engine " + s.path("byAgreement"));
        out.println("Not applied " + s.path("notApplied"));
        if (result.path("markup").isObject()) {
            out.println("Markup job " + result.path("markup").path("jobId").asText() + ": controls applied " + s.path("markupControlsApplied").asInt()
                    + ", for review " + s.path("markupControlsForReview").asInt() + "; child rows applied " + s.path("markupRowsApplied").asInt()
                    + ", for review " + s.path("markupRowsForReview").asInt() + " " + s.path("markupNotApplied"));
        }
        out.println("Written to " + file.toAbsolutePath().normalize());
    }
}
