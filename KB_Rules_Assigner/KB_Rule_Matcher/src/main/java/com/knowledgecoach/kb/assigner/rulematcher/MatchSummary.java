package com.knowledgecoach.kb.assigner.rulematcher;

import java.util.Map;

/**
 * Purpose: the result of a matcher run: which run it was, what it counted, and how the proposals were decided.
 * Place: returned by {@link RuleMatcher}; the details are in the run database under the same run id.
 */
public record MatchSummary(
        String runId, String status, String targetCode, String buildId, String buildStatus,
        Long parentDocumentId, String parentFormCode, String parentDecisionMode,
        long tables, long proposals, long alignments, long parameterMappings, long controlProposals,
        Map<String, Long> outcomes, String error) {

    public boolean succeeded() {
        return "SUCCEEDED".equals(status);
    }
}
