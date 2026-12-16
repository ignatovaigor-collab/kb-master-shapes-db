package com.knowledgecoach.kb.assigner.common.handoff;

import java.util.List;

/**
 * Purpose: the hand-off from stage 1 to stage 2: the parent of a target, who decided, and on what evidence.
 * Place: written by KB_Parent_Selector, read by KB_Rule_Matcher; the mode records who chose the parent.
 * Contract: NO_VALID_PARENT has no parent fields; CONFIRMED and NO_VALID_PARENT need an analyst and a rationale.
 * Verification: ParentDecisionTest.
 */
public record ParentDecision(
        String schema, String targetCode, Mode mode, Long parentDocumentId, String parentTitle, String parentFormCode,
        String relationship, Double score, Double structuralScore, String analyst, String rationale,
        String kbBuildId, String kbManifestSha256, String decidedAt, List<ParentCandidate> candidates) {

    public static final String SCHEMA = "parent-decision/1";

    /** CONFIRMED: an analyst chose the parent. RECOMMENDED: the top-ranked one, not confirmed. */
    public enum Mode { CONFIRMED, RECOMMENDED, NO_VALID_PARENT }

    public ParentDecision {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        if (mode == Mode.NO_VALID_PARENT) {
            if (parentDocumentId != null) throw new IllegalArgumentException("NO_VALID_PARENT cannot name a parent");
        } else if (parentDocumentId == null || parentFormCode == null) {
            throw new IllegalArgumentException(mode + " needs a parent document");
        }
        if (mode != Mode.RECOMMENDED && (blank(analyst) || blank(rationale))) {
            throw new IllegalArgumentException(mode + " needs an analyst and a rationale");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
