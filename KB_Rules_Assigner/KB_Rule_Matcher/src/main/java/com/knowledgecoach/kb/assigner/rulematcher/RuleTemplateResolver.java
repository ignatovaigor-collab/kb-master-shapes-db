package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.BundleComponent;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.RuleBundle;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Purpose: loads the transfer bundles of a matched table shape for one transfer scope, best eligibility first.
 * Place: copied from the Studio's RuleTemplateResolver; used for tables that fall back to corpus evidence.
 */
final class RuleTemplateResolver {

    List<RuleBundle> resolve(Connection kb, String buildId, String shapeId, String transferScope) throws Exception {
        List<RuleBundle> result = new ArrayList<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT b.bundle_pk, b.bundle_key, b.rule_id, b.rule_name,
                       b.source_shape_id, b.parameter_recipe_pk, b.support_count,
                       b.distinct_document_count, b.distinct_form_count, b.distinct_title_count,
                       b.required_parameter_count, b.mapped_parameter_count,
                       b.required_control_count, b.mapped_control_count, b.component_count,
                       b.parameter_mapping_complete, b.conflict_count,
                       s.transfer_scope, s.eligibility_class, s.confidence,
                       s.automatic_gate_pass, s.rationale, s.gate_evidence_json
                FROM ref_rule_transfer_bundle b
                JOIN ref_rule_transfer_bundle_scope_eligibility s
                  ON s.build_id=b.build_id AND s.bundle_pk=b.bundle_pk
                WHERE b.build_id=? AND b.source_shape_id=? AND s.transfer_scope=?
                ORDER BY CASE s.eligibility_class
                           WHEN 'COMPLETE_TRANSFER_ELIGIBLE' THEN 0
                           WHEN 'REVIEW_ONLY' THEN 1
                           WHEN 'CONFLICTING_COMPONENTS' THEN 2
                           WHEN 'INCOMPLETE_COMPONENTS' THEN 3
                           ELSE 4 END,
                         b.rule_name, b.bundle_key""")) {
            statement.setString(1, buildId);
            statement.setString(2, shapeId);
            statement.setString(3, transferScope);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long bundlePk = rows.getLong(1);
                    result.add(new RuleBundle(bundlePk, rows.getString(2), rows.getString(3),
                            rows.getString(4), rows.getString(5), rows.getLong(6), rows.getInt(7),
                            rows.getInt(8), rows.getInt(9), rows.getInt(10), rows.getInt(11),
                            rows.getInt(12), rows.getInt(13), rows.getInt(14), rows.getInt(15),
                            rows.getInt(16) == 1, rows.getInt(17), rows.getString(18),
                            rows.getString(19), rows.getDouble(20), rows.getInt(21) == 1,
                            rows.getString(22), rows.getString(23),
                            loadComponents(kb, buildId, bundlePk)));
                }
            }
        }
        return List.copyOf(result);
    }

    private static List<BundleComponent> loadComponents(Connection kb, String buildId, long bundlePk)
            throws Exception {
        List<BundleComponent> result = new ArrayList<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT c.bundle_component_pk, c.recipe_pk, c.component_type,
                       c.parameter_descriptor, c.component_position, c.required_flag,
                       r.recipe_type, r.source_anchor_id, r.parameter_role,
                       r.control_signature, r.recipe_key, c.evidence_json
                FROM ref_rule_transfer_bundle_component c
                JOIN ref_rule_recipe r
                  ON r.build_id=c.build_id AND r.recipe_pk=c.recipe_pk
                WHERE c.build_id=? AND c.bundle_pk=?
                ORDER BY c.component_position, c.bundle_component_pk""")) {
            statement.setString(1, buildId);
            statement.setLong(2, bundlePk);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.add(new BundleComponent(
                        rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4),
                        rows.getInt(5), rows.getInt(6) == 1, rows.getString(7), rows.getString(8),
                        rows.getString(9), rows.getString(10), rows.getString(11), rows.getString(12)));
            }
        }
        return List.copyOf(result);
    }
}
