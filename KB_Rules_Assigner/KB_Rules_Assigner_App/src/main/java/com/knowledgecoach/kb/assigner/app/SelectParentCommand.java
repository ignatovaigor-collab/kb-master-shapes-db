package com.knowledgecoach.kb.assigner.app;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.HandoffJson;
import com.knowledgecoach.kb.assigner.common.handoff.ParentCandidate;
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
 * Purpose: stage 1 on the command line: rank KB parents for one target and write the parent decision file.
 * Place: calls KB_Parent_Selector; without --confirm or --no-valid-parent the decision is only RECOMMENDED.
 * Contract: --confirm, --confirm-top and --no-valid-parent exclude each other and need --analyst and --rationale.
 * Verification: SelectParentCommandTest.
 */
final class SelectParentCommand {

    static final Set<String> VALUE_OPTIONS = Set.of("--kb-db", "--target", "--build", "--config", "--top", "--out-dir",
            "--confirm", "--analyst", "--rationale");
    static final Set<String> FLAG_OPTIONS = Set.of("--no-valid-parent", "--confirm-top");
    static final String DEFAULT_CONFIG = "KB_Config/parent_ranking.json";
    static final String DEFAULT_OUT_DIR = "KB_Rules_Work/parent_decisions";

    private SelectParentCommand() {}

    static int run(Options options, PrintStream out) throws Exception {
        boolean confirm = options.get("--confirm") != null;
        boolean none = options.flag("--no-valid-parent");
        boolean top1 = options.flag("--confirm-top");
        if ((confirm ? 1 : 0) + (none ? 1 : 0) + (top1 ? 1 : 0) > 1) {
            throw new IllegalArgumentException("--confirm, --confirm-top and --no-valid-parent exclude each other");
        }
        if ((confirm || none || top1) && (options.get("--analyst") == null || options.get("--rationale") == null)) {
            throw new IllegalArgumentException("A decision by an analyst needs --analyst and --rationale");
        }
        int top = options.get("--top") == null ? 10 : Integer.parseInt(options.get("--top"));
        if (top < 1) throw new IllegalArgumentException("--top must be at least 1");
        Path configFile = Path.of(options.get("--config") == null ? DEFAULT_CONFIG : options.get("--config"));
        if (!Files.isRegularFile(configFile)) throw new IllegalArgumentException("Ranking config not found: " + configFile);

        KbDatabase kb = KbDatabase.open(Path.of(options.required("--kb-db")));
        KbDatabase.BuildInfo build = kb.requireBuild(options.get("--build"));
        TargetDocument target = TargetDocumentLoader.load(Path.of(options.required("--target")), "Target package");
        List<TargetTableProfile> tables = TargetDocumentLoader.profiles(target);

        long started = System.nanoTime();
        KbParentCatalog catalog = KbParentCatalog.load(kb, build.buildId());
        out.println("Target " + target.documentCode() + ": " + tables.size() + " visible table(s)");
        out.println("KB build " + build.buildId() + (build.shadowOnly() ? " (shadow runs only)" : "") + ": "
                + catalog.documents().size() + " documents loaded in " + (System.nanoTime() - started) / 1_000_000_000 + " s");

        ParentPolicy policy = new ParentPolicy(new ParentRanker(catalog, ParentRankingConfig.load(configFile)), catalog, build,
                Clock.systemUTC());
        ParentDecision decision;
        if (none) {
            decision = policy.noValidParent(target.documentCode(), tables, options.get("--analyst"), options.get("--rationale"));
        } else if (top1) {
            ParentDecision recommended = policy.recommend(target.documentCode(), tables);
            decision = policy.confirm(target.documentCode(), tables, String.valueOf(recommended.parentDocumentId()),
                    options.get("--analyst"), options.get("--rationale"));
        } else if (confirm) {
            decision = policy.confirm(target.documentCode(), tables, options.get("--confirm"), options.get("--analyst"),
                    options.get("--rationale"));
        } else {
            decision = policy.recommend(target.documentCode(), tables);
        }

        out.println(" rank  doc    form       relationship               score  structural  title");
        for (ParentCandidate c : decision.candidates().subList(0, Math.min(top, decision.candidates().size()))) {
            out.printf(" %4d  %-5d  %-9s  %-24s  %.4f  %.4f      %s%n", c.rank(), c.documentId(), c.formCode(),
                    c.relationship(), c.score(), c.structuralScore(), c.title());
        }
        if (decision.mode() == ParentDecision.Mode.NO_VALID_PARENT) {
            out.println("Decision: NO_VALID_PARENT by " + decision.analyst());
        } else {
            out.println("Decision: " + decision.mode() + " parent " + decision.parentFormCode() + " (document "
                    + decision.parentDocumentId() + ", " + decision.relationship() + ")");
        }
        Path file = Path.of(options.get("--out-dir") == null ? DEFAULT_OUT_DIR : options.get("--out-dir"))
                .resolve(decision.targetCode() + ".parent-decision.json");
        HandoffJson.write(file, decision);
        out.println("Written: " + file.toAbsolutePath().normalize());
        return 0;
    }
}
