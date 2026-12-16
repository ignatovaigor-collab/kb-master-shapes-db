package com.knowledgecoach.kb.assigner.parentselector;

import com.knowledgecoach.kb.assigner.common.handoff.ParentCandidate;
import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Purpose: ranks every KB document as a possible parent of a target by form code, mapping and table similarity.
 * Place: stage 1 of KB_Rules_Assigner; scores and order are the Studio's ReferenceRepository.candidates, kept equal.
 * Contract: similarity is evidence, not proof of lineage; only an analyst confirms a parent (see {@link ParentPolicy}).
 * Verification: ParentRankerTest and the parent-ranking parity run against the Studio.
 */
public final class ParentRanker {

    private record Scored(KbDocument document, double score, double structuralScore, String relationship, String rationale) {}

    private final KbParentCatalog catalog;
    private final ParentRankingConfig config;

    public ParentRanker(KbParentCatalog catalog, ParentRankingConfig config) {
        this.catalog = catalog;
        this.config = config;
    }

    public List<ParentCandidate> rank(String targetCode, List<TargetTableProfile> targetTables, int limit) {
        if (targetCode == null || targetCode.isBlank()) throw new IllegalArgumentException("targetCode is required");
        String code = targetCode.toUpperCase(Locale.ROOT);
        String overrideCode = config.overrideFor(code);
        String targetFamily = familyOf(code);
        List<Scored> scored = new ArrayList<>();

        for (KbDocument document : catalog.documents()) {
            TableComparator.Comparison comparison = TableComparator.compare(targetTables, catalog.tables(document.documentId()));
            boolean exact = code.equalsIgnoreCase(document.formCode());
            boolean override = overrideCode != null && overrideCode.equalsIgnoreCase(document.formCode());
            boolean preferredTitle = config.preferredTitle() != null && config.preferredTitle().equalsIgnoreCase(document.title());
            boolean samePrefix = targetFamily.equalsIgnoreCase(document.family());

            String relationship;
            double score;
            String rationale;
            if (exact) {
                relationship = ParentCandidate.SAME_FORM_CODE;
                score = 0.55 * comparison.overallScore() + 0.35 + (preferredTitle ? 0.10 : 0.05);
                rationale = "Same form code; structural score is shown separately and analyst confirmation is still required";
            } else if (override) {
                relationship = ParentCandidate.ANALYST_MAPPING_REQUIRED;
                score = 0.70 * comparison.overallScore() + 0.20 + (preferredTitle ? 0.10 : 0.05);
                rationale = "Configured business-equivalent form; verify lineage before confirmation";
            } else {
                relationship = ParentCandidate.STRUCTURAL_SIMILARITY;
                score = 0.88 * comparison.overallScore() + (preferredTitle ? 0.08 : 0.0) + (samePrefix ? 0.04 : 0.0);
                rationale = "Corpus-wide structural candidate; similarity is evidence, not proof of lineage";
            }
            scored.add(new Scored(document, TableComparator.clamp(score), comparison.overallScore(), relationship, rationale));
        }

        scored.sort(Comparator.comparingDouble(Scored::score).reversed()
                .thenComparing(Comparator.comparingInt((Scored row) -> row.document().ruleInstances()).reversed())
                .thenComparing(row -> row.document().formCode())
                .thenComparingLong(row -> row.document().documentId()));

        int size = Math.min(Math.max(limit, 1), scored.size());
        List<ParentCandidate> result = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            Scored row = scored.get(index);
            KbDocument document = row.document();
            result.add(new ParentCandidate(index + 1, document.documentId(), document.title(), document.formCode(),
                    document.family(), document.tables(), document.objects(), document.controls(), document.ruleInstances(),
                    document.ruleTypes(), row.relationship(), round(row.score()), round(row.structuralScore()), row.rationale()));
        }
        return List.copyOf(result);
    }

    private static String familyOf(String code) {
        int dash = code.indexOf('-');
        return dash > 0 ? code.substring(0, dash) : code;
    }

    private static double round(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }
}
