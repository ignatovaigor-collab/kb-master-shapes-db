package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.HandoffJson;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
import com.knowledgecoach.kb.assigner.rulematcher.MatchRequest;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSummary;
import com.knowledgecoach.kb.assigner.rulematcher.RuleMatcher;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;

/**
 * Purpose: stage 2a on the command line: place the selected parent's rules on a target and record the run.
 * Place: reads the parent decision written by select-parent; calls KB_Rule_Matcher; writes only the run database.
 * Contract: exit 0 when the run succeeded, 1 on an error or a failed document; the KB is opened read-only.
 * Verification: MatchRulesCommandTest.
 */
final class MatchRulesCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--kb-db", "--build", "--target", "--parent-decision", "--run-db",
            "--run-id", "--min-score", "--min-margin", "--max-candidates", "--no-parent-level", "--siblings", "--foreign-min-score");
    static final String DEFAULT_RUN_DB = "KB_Rules_Work/runs.db";

    private MatchRulesCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        Path decisionFile = Path.of(options.required("--parent-decision"));
        if (!Files.isRegularFile(decisionFile)) throw new IllegalArgumentException("Parent decision not found: " + decisionFile);
        Path targetFile = Path.of(options.required("--target"));
        if (!Files.isRegularFile(targetFile)) throw new IllegalArgumentException("Target file not found: " + targetFile);
        ParentDecision decision = HandoffJson.read(decisionFile, ParentDecision.class);

        KbDatabase kb = KbDatabase.open(Path.of(options.required("--kb-db")));
        KbDatabase.BuildInfo build = kb.requireBuild(options.get("--build"));
        MatchRequest.requireDecisionFitsBuild(decision, build);
        RunDatabase runDatabase = RunDatabase.open(Path.of(options.get("--run-db") == null ? DEFAULT_RUN_DB
                : options.get("--run-db")));
        MatchRequest request = new MatchRequest(kb, build, runDatabase, targetFile, decision, options.get("--run-id"),
                number(options, "--min-score", MatchRequest.DEFAULT_MINIMUM_SCORE),
                number(options, "--min-margin", MatchRequest.DEFAULT_MINIMUM_MARGIN),
                options.get("--max-candidates") == null ? MatchRequest.DEFAULT_MAXIMUM_CANDIDATES
                        : Integer.parseInt(options.get("--max-candidates")),
                Clock.systemUTC(), options.get("--no-parent-level") == null ? 0
                        : Integer.parseInt(options.get("--no-parent-level")),
                siblingIndex(options), number(options, "--foreign-min-score", MatchRequest.DEFAULT_FOREIGN_MINIMUM_SCORE));

        out.println("Target " + decision.targetCode() + ", parent decision " + decision.mode()
                + (decision.parentFormCode() == null ? "" : " " + decision.parentFormCode()
                        + " (document " + decision.parentDocumentId() + ")"));
        MatchSummary summary = new RuleMatcher().run(request);
        out.println("Run " + summary.runId() + " on KB build " + summary.buildId()
                + (build.shadowOnly() ? " (shadow runs only)" : "") + ": " + summary.status());
        out.println("  tables " + summary.tables() + ", proposals " + summary.proposals() + ", alignments "
                + summary.alignments() + ", parameter mappings " + summary.parameterMappings()
                + ", control proposals " + summary.controlProposals());
        summary.outcomes().forEach((outcome, count) -> out.println("  " + outcome + ": " + count));
        foreignLine(runDatabase, summary.runId(), out);
        if (summary.error() != null) out.println("  Error: " + summary.error());
        out.println("Run database: " + runDatabase.file());
        return summary.succeeded() ? 0 : 1;
    }

    private static double number(Options options, String name, double fallback) {
        return options.get(name) == null ? fallback : Double.parseDouble(options.get(name));
    }

    /** The title's sibling index, or none: without it every reference into another form stays as the KB has it. */
    static SiblingIndex siblingIndex(Options options) throws java.io.IOException {
        String file = options.get("--siblings");
        if (file == null) return null;
        if (!Files.isRegularFile(Path.of(file))) throw new IllegalArgumentException("Siblings file not found: " + file);
        return SiblingIndex.read(Path.of(file));
    }

    private static void foreignLine(RunDatabase runDatabase, String runId, PrintStream out) throws Exception {
        try (java.sql.Connection c = runDatabase.connect();
             java.sql.PreparedStatement s = c.prepareStatement(
                     "SELECT status, COUNT(*) FROM run_foreign_reference WHERE inheritance_run_id=? GROUP BY status ORDER BY status")) {
            s.setString(1, runId);
            StringBuilder line = new StringBuilder();
            try (java.sql.ResultSet r = s.executeQuery()) {
                while (r.next()) line.append(line.length() == 0 ? "" : ", ").append(r.getString(1)).append(' ').append(r.getInt(2));
            }
            if (line.length() > 0) out.println("  references into other forms: " + line);
        }
    }
}
