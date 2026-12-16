package com.knowledgecoach.kb.assigner.common.handoff;

/** One ranked KB document that could be the parent of a target; counts are the KB document's own. */
public record ParentCandidate(
        int rank, long documentId, String title, String formCode, String family,
        int tables, int objects, int controls, int ruleInstances, int ruleTypes,
        String relationship, double score, double structuralScore, String rationale) {

    public static final String SAME_FORM_CODE = "SAME_FORM_CODE";
    public static final String ANALYST_MAPPING_REQUIRED = "ANALYST_MAPPING_REQUIRED";
    public static final String STRUCTURAL_SIMILARITY = "STRUCTURAL_SIMILARITY";
}
