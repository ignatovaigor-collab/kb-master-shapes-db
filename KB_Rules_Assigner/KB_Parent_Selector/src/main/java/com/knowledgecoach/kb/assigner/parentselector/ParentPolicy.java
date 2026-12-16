package com.knowledgecoach.kb.assigner.parentselector;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.ParentCandidate;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import java.time.Clock;
import java.util.List;
import java.util.Locale;

/**
 * Purpose: turns a ranking into a parent decision: recommended, confirmed by an analyst, or no valid parent.
 * Place: stage 1 of KB_Rules_Assigner; only confirm() and noValidParent() claim an analyst's decision on lineage.
 * Contract: a parent is named by KB document id or by a form code that matches exactly one KB document.
 * Verification: ParentPolicyTest.
 */
public final class ParentPolicy {

    /** How many ranked candidates a decision keeps as audit evidence. */
    public static final int AUDIT_CANDIDATES = 10;

    private final ParentRanker ranker;
    private final KbParentCatalog catalog;
    private final KbDatabase.BuildInfo build;
    private final Clock clock;

    public ParentPolicy(ParentRanker ranker, KbParentCatalog catalog, KbDatabase.BuildInfo build, Clock clock) {
        this.ranker = ranker;
        this.catalog = catalog;
        this.build = build;
        this.clock = clock;
    }

    /** The top-ranked KB document, not confirmed by an analyst. */
    public ParentDecision recommend(String targetCode, List<TargetTableProfile> tables) {
        List<ParentCandidate> ranked = ranker.rank(targetCode, tables, AUDIT_CANDIDATES);
        if (ranked.isEmpty()) throw new IllegalStateException("The KB build has no documents to rank");
        return decision(targetCode, ParentDecision.Mode.RECOMMENDED, ranked.get(0), null,
                "Highest-ranked KB source used automatically; not confirmed by an analyst.", ranked);
    }

    /** The KB document the analyst chose, by document id or by form code. */
    public ParentDecision confirm(String targetCode, List<TargetTableProfile> tables, String parentRef,
            String analyst, String rationale) {
        List<ParentCandidate> all = ranker.rank(targetCode, tables, catalog.documents().size());
        ParentCandidate chosen = find(all, parentRef);
        return decision(targetCode, ParentDecision.Mode.CONFIRMED, chosen, analyst, rationale,
                all.subList(0, Math.min(AUDIT_CANDIDATES, all.size())));
    }

    /** The analyst's statement that the KB holds no valid parent for the target. */
    public ParentDecision noValidParent(String targetCode, List<TargetTableProfile> tables, String analyst, String rationale) {
        List<ParentCandidate> ranked = ranker.rank(targetCode, tables, AUDIT_CANDIDATES);
        return decision(targetCode, ParentDecision.Mode.NO_VALID_PARENT, null, analyst, rationale, ranked);
    }

    private static ParentCandidate find(List<ParentCandidate> all, String parentRef) {
        if (parentRef == null || parentRef.isBlank()) throw new IllegalArgumentException("A parent document is required");
        String ref = parentRef.strip();
        if (ref.matches("\\d+")) {
            long id = Long.parseLong(ref);
            return all.stream().filter(c -> c.documentId() == id).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No KB document with id " + id));
        }
        List<ParentCandidate> byCode = all.stream().filter(c -> ref.toUpperCase(Locale.ROOT).equals(c.formCode().toUpperCase(Locale.ROOT))).toList();
        if (byCode.isEmpty()) throw new IllegalArgumentException("No KB document with form code " + ref);
        if (byCode.size() > 1) {
            throw new IllegalArgumentException("Form code " + ref + " matches " + byCode.size()
                    + " KB documents; name one by id: " + byCode.stream().map(c -> c.documentId() + " (" + c.title() + ")").toList());
        }
        return byCode.get(0);
    }

    private ParentDecision decision(String targetCode, ParentDecision.Mode mode, ParentCandidate parent, String analyst,
            String rationale, List<ParentCandidate> candidates) {
        return new ParentDecision(ParentDecision.SCHEMA, targetCode.toUpperCase(Locale.ROOT), mode,
                parent == null ? null : parent.documentId(), parent == null ? null : parent.title(),
                parent == null ? null : parent.formCode(), parent == null ? null : parent.relationship(),
                parent == null ? null : parent.score(), parent == null ? null : parent.structuralScore(),
                analyst, rationale, build.buildId(), build.sourceManifestSha256(), clock.instant().toString(), candidates);
    }
}
