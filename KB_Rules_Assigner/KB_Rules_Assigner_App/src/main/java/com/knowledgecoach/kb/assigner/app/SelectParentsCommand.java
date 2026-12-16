package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.HandoffJson;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import com.knowledgecoach.kb.assigner.parentselector.KbParentCatalog;
import com.knowledgecoach.kb.assigner.parentselector.ParentPolicy;
import com.knowledgecoach.kb.assigner.parentselector.ParentRanker;
import com.knowledgecoach.kb.assigner.parentselector.ParentRankingConfig;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Set;

/**
 * Purpose: stage 1 for many targets in one run: the KB loads once, then each target is ranked and its decision written.
 * Place: the batch form of select-parent; --targets is a JSON array of {target, outDir}.
 * Contract: one tab-separated RESULT line per target (OK or FAILED, index, details); a failure does not stop the rest.
 * Verification: SelectParentCommandTest.
 */
final class SelectParentsCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--kb-db", "--targets", "--build", "--config", "--analyst", "--rationale");
    static final Set<String> FLAG_OPTIONS = Set.of("--confirm-top");

    private SelectParentsCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        boolean confirmTop = options.flag("--confirm-top");
        if (confirmTop && (options.get("--analyst") == null || options.get("--rationale") == null)) {
            throw new IllegalArgumentException("A decision by an analyst needs --analyst and --rationale");
        }
        Path configFile = Path.of(options.get("--config") == null ? SelectParentCommand.DEFAULT_CONFIG : options.get("--config"));
        if (!Files.isRegularFile(configFile)) throw new IllegalArgumentException("Ranking config not found: " + configFile);
        Path targetsFile = Path.of(options.required("--targets"));
        if (!Files.isRegularFile(targetsFile)) throw new IllegalArgumentException("Targets file not found: " + targetsFile);
        JsonNode jobs = new ObjectMapper().readTree(targetsFile.toFile());
        if (!jobs.isArray() || jobs.isEmpty()) throw new IllegalArgumentException("--targets must hold a JSON array of {target, outDir}");

        KbDatabase kb = KbDatabase.open(Path.of(options.required("--kb-db")));
        KbDatabase.BuildInfo build = kb.requireBuild(options.get("--build"));
        long started = System.nanoTime();
        KbParentCatalog catalog = KbParentCatalog.load(kb, build.buildId());
        out.println("KB build " + build.buildId() + (build.shadowOnly() ? " (shadow runs only)" : "") + ": " + catalog.documents().size()
                + " documents loaded once in " + (System.nanoTime() - started) / 1_000_000_000 + " s for " + jobs.size() + " target(s)");
        ParentPolicy policy = new ParentPolicy(new ParentRanker(catalog, ParentRankingConfig.load(configFile)), catalog, build, Clock.systemUTC());

        int failed = 0;
        for (int i = 0; i < jobs.size(); i++) {
            try {
                out.println("RESULT\tOK\t" + i + "\t" + rankOne(policy, jobs.get(i), confirmTop, options));
            } catch (Exception e) {
                failed++;
                out.println("RESULT\tFAILED\t" + i + "\t" + oneLine(e));
            }
        }
        out.println("Ranked " + (jobs.size() - failed) + " of " + jobs.size() + " target(s)");
        return 0;
    }

    /** Ranks one target, writes its decision file and returns "code, mode, parent form" for the RESULT line. */
    private static String rankOne(ParentPolicy policy, JsonNode job, boolean confirmTop, Options options) throws Exception {
        TargetDocument target = TargetDocumentLoader.load(Path.of(job.path("target").asText()), "Target package");
        List<TargetTableProfile> tables = TargetDocumentLoader.profiles(target);
        ParentDecision decision = policy.recommend(target.documentCode(), tables);
        if (confirmTop) {
            decision = policy.confirm(target.documentCode(), tables, String.valueOf(decision.parentDocumentId()), options.get("--analyst"),
                    options.get("--rationale"));
        }
        HandoffJson.write(Path.of(job.path("outDir").asText()).resolve(decision.targetCode() + ".parent-decision.json"), decision);
        return decision.targetCode() + "\t" + decision.mode() + "\t" + decision.parentFormCode();
    }

    private static String oneLine(Exception e) {
        String text = e.getMessage() == null ? e.toString() : e.getMessage();
        return text.replaceAll("[\\r\\n\\t]+", " ").trim();
    }
}
