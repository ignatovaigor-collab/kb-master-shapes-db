package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectRuleInstance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: gathers the rule-specific safety evidence for a rule the selected parent carries.
 * Place: copied from the Studio's DirectRuleEligibilityEvaluator; the parent itself is excluded as evidence.
 */
final class DirectRuleEligibilityEvaluator {

    Evidence evaluate(Connection kb, String buildId, DirectRuleInstance rule, String sourceShapeId,
            long selectedParentDocumentId) throws Exception {
        String eligibility = null;
        Double eligibilityConfidence = null;
        int eligibilitySupport = 0;
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT eligibility_class,confidence,support_count
                FROM ref_rule_scope_eligibility
                WHERE build_id=? AND rule_id=? AND transfer_scope='WITHIN_LINEAGE'
                  AND placement_method='COMPLETE_PARAMETER_SET'
                ORDER BY CASE eligibility_class WHEN 'TRANSFER_ELIGIBLE' THEN 0
                         WHEN 'REVIEW_ONLY' THEN 1 ELSE 2 END,confidence DESC LIMIT 1""")) {
            statement.setString(1, buildId);
            statement.setString(2, rule.ruleId());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    eligibility = row.getString(1);
                    eligibilityConfidence = nullableDouble(row, 2);
                    eligibilitySupport = row.getInt(3);
                }
            }
        }
        int bundleSupport = 0;
        int documents = 0;
        int conflicts = 0;
        boolean completeRecipe = false;
        if (sourceShapeId != null) try (PreparedStatement statement = kb.prepareStatement("""
                SELECT MAX(support_count),MAX(distinct_document_count),MIN(conflict_count),
                       MAX(parameter_mapping_complete)
                FROM ref_rule_transfer_bundle
                WHERE build_id=? AND rule_id=? AND source_shape_id=?""")) {
            statement.setString(1, buildId);
            statement.setString(2, rule.ruleId());
            statement.setString(3, sourceShapeId);
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    bundleSupport = row.getInt(1);
                    documents = row.getInt(2);
                    conflicts = row.getInt(3);
                    completeRecipe = row.getInt(4) == 1;
                }
            }
        }
        boolean publishedEligible = "TRANSFER_ELIGIBLE".equals(eligibility)
                || "COMPLETE_TRANSFER_ELIGIBLE".equals(eligibility);
        boolean sameRuleCorroborated = completeRecipe && conflicts == 0 && documents >= 2;
        String status = publishedEligible ? "ELIGIBLE"
                : sameRuleCorroborated ? "SAME_RULE_CORROBORATED"
                : "NOT_STRUCTURALLY_TRANSFERABLE".equals(eligibility) ? "CONFLICTING"
                : "INSUFFICIENT_EVIDENCE";
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("ruleId", rule.ruleId());
        details.put("sourceShapeId", sourceShapeId == null ? "NOT_AVAILABLE" : sourceShapeId);
        details.put("selectedParentDocumentId", selectedParentDocumentId);
        details.put("selectedParentExcludedFromIndependentRequirement", true);
        details.put("eligibilityClass", eligibility == null ? "NOT_AVAILABLE" : eligibility);
        details.put("eligibilityConfidence", eligibilityConfidence == null ? 0.0 : eligibilityConfidence);
        details.put("eligibilitySupport", eligibilitySupport);
        details.put("sameRuleShapeSupport", bundleSupport);
        details.put("sameRuleDistinctDocuments", documents);
        details.put("completeParameterRecipe", completeRecipe);
        details.put("conflictCount", conflicts);
        return new Evidence(status, publishedEligible, sameRuleCorroborated,
                eligibility, eligibilityConfidence, documents, completeRecipe, conflicts,
                Map.copyOf(details));
    }

    private static Double nullableDouble(ResultSet row, int index) throws Exception {
        double value = row.getDouble(index);
        return row.wasNull() ? null : value;
    }

    record Evidence(String status, boolean publishedEligible,
            boolean sameRuleCorroborated, String eligibilityClass,
            Double eligibilityConfidence, int distinctDocuments,
            boolean completeRecipe, int conflictCount, Map<String, Object> details) {
        boolean automaticSupport() { return publishedEligible || sameRuleCorroborated; }
    }
}
