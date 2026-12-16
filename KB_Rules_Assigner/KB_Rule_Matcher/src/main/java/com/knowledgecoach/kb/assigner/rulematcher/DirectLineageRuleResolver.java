package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameter;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameterGroup;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectRuleInstance;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MAPPER;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.normalize;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: loads the human-authored rule instances and their ordered parameters of the selected parent document.
 * Place: copied from the Studio's DirectLineageRuleResolver; the KB text and control lookups are unchanged.
 */
final class DirectLineageRuleResolver {

    List<DirectRuleInstance> resolve(Connection kb, String buildId, long parentDocumentId) throws Exception {
        Map<Long, MutableRule> rules = new LinkedHashMap<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT rule_instance_pk,source_rule_instance_id,rule_id,rule_name,
                       category_id,provenance
                FROM ref_rule_instance
                WHERE build_id=? AND document_id=?
                ORDER BY rule_instance_pk""")) {
            statement.setString(1, buildId);
            statement.setLong(2, parentDocumentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) rules.put(rows.getLong(1), new MutableRule(
                        rows.getLong(1), parentDocumentId, rows.getString(2), rows.getString(3),
                        rows.getString(4), rows.getString(5), rows.getString(6)));
            }
        }

        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT g.rule_instance_pk,g.group_pk,g.group_position,g.group_name,
                       g.type_hint,g.can_repeat,g.min_occurrences
                FROM ref_rule_parameter_group g
                JOIN ref_rule_instance r
                  ON r.build_id=g.build_id AND r.rule_instance_pk=g.rule_instance_pk
                WHERE g.build_id=? AND r.document_id=?
                ORDER BY g.rule_instance_pk,g.group_position,g.group_pk""")) {
            statement.setString(1, buildId);
            statement.setLong(2, parentDocumentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    MutableRule rule = rules.get(rows.getLong(1));
                    if (rule == null) throw new IllegalStateException("Group refers to unknown rule instance");
                    Integer canRepeatValue = nullableInt(rows, 6);
                    rule.parameterGroups.add(new DirectParameterGroup(
                            rows.getLong(2), rows.getInt(3), rows.getString(4), rows.getString(5),
                            canRepeatValue == null ? null : canRepeatValue == 1,
                            nullableInt(rows, 7)));
                }
            }
        }

        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT r.rule_instance_pk,g.group_pk,p.parameter_pk,g.group_position,p.parameter_position,
                       p.repetition_index,COALESCE(p.parameter_role,p.parameter_name),p.can_be_null,
                       p.resolution_status,p.raw_parameter_json,p.input_value_json,p.referenced_landlord_uri,
                       p.referenced_original_object_id,p.referenced_object_pk,p.referenced_document_id,
                       p.referenced_form_uri,o.document_id,o.canonical_id,o.object_type,o.source_layer,
                       o.sequence_index,o.table_ordinal,o.row_ordinal,o.cell_ordinal,
                       COALESCE(
                           CASE WHEN o.normalized_text IS NOT NULL
                                  AND TRIM(REPLACE(o.normalized_text,CHAR(160),' '))<>''
                                  AND LOWER(TRIM(o.normalized_text)) NOT LIKE '<!doctype%'
                                  AND TRIM(o.normalized_text) NOT LIKE '[[%'
                                  AND TRIM(o.normalized_text) NOT LIKE '{%'
                                THEN o.normalized_text END,
                           (SELECT previous.normalized_text
                              FROM ref_document_object previous
                             WHERE previous.build_id=o.build_id
                               AND previous.document_id=o.document_id
                               AND previous.sequence_index<o.sequence_index
                               AND (o.table_ordinal IS NULL
                                    OR previous.table_ordinal=o.table_ordinal)
                               AND (o.row_ordinal IS NULL
                                    OR previous.row_ordinal=o.row_ordinal)
                               AND previous.normalized_text IS NOT NULL
                               AND TRIM(REPLACE(previous.normalized_text,CHAR(160),' '))<>''
                               AND LOWER(TRIM(previous.normalized_text)) NOT LIKE '<!doctype%'
                               AND TRIM(previous.normalized_text) NOT LIKE '[[%'
                               AND TRIM(previous.normalized_text) NOT LIKE '{%'
                             ORDER BY previous.sequence_index DESC
                             LIMIT 1)),
                       COALESCE(
                           (SELECT group_concat(ic.control_type || ':' || COALESCE(ic.option_signature,''),'|')
                              FROM ref_input_control ic
                             WHERE ic.build_id=p.build_id AND ic.object_pk=p.referenced_object_pk),
                           CASE WHEN p.accepts_input=1 OR p.input_type IS NOT NULL
                                THEN COALESCE(p.input_type,'text') || ':' END)
                FROM ref_rule_instance r
                JOIN ref_rule_parameter_group g
                  ON g.build_id=r.build_id AND g.rule_instance_pk=r.rule_instance_pk
                JOIN ref_rule_parameter p
                  ON p.build_id=g.build_id AND p.group_pk=g.group_pk
                LEFT JOIN ref_document_object o
                  ON o.build_id=p.build_id AND o.object_pk=p.referenced_object_pk
                WHERE r.build_id=? AND r.document_id=?
                ORDER BY r.rule_instance_pk,g.group_position,p.parameter_position,p.repetition_index,
                         p.parameter_pk""")) {
            statement.setString(1, buildId);
            statement.setLong(2, parentDocumentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    MutableRule rule = rules.get(rows.getLong(1));
                    if (rule == null) throw new IllegalStateException("Parameter refers to unknown rule instance");
                    rule.parameters.add(new DirectParameter(
                            rows.getLong(3), rows.getLong(2), rows.getInt(4), rows.getInt(5), rows.getInt(6),
                            rows.getString(7), rows.getInt(8) == 1, rows.getString(9),
                            providedValueJson(rows.getString(10), rows.getString(11)),
                            rows.getString(12), rows.getString(13), nullableLong(rows, 14),
                            nullableLong(rows, 15), rows.getString(16), nullableLong(rows, 17),
                            rows.getString(18), rows.getString(19), rows.getString(20),
                            nullableInt(rows, 21), nullableInt(rows, 22), nullableInt(rows, 23),
                            nullableInt(rows, 24), rows.getString(25), rows.getString(26)));
                }
            }
        }

        Map<Integer, Long> tableByOrdinal = new LinkedHashMap<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT occurrence_position,table_object_pk
                FROM ref_table_shape_source
                WHERE build_id=? AND document_id=?
                ORDER BY occurrence_position""")) {
            statement.setString(1, buildId);
            statement.setLong(2, parentDocumentId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) tableByOrdinal.put(rows.getInt(1), rows.getLong(2));
            }
        }

        List<DirectRuleInstance> result = new ArrayList<>();
        for (MutableRule rule : rules.values()) {
            DirectParameter primary = rule.parameters.stream()
                    .filter(row -> row.sourceTableOrdinal() != null)
                    .min(Comparator.comparingInt(DirectLineageRuleResolver::parameterPriority)
                            .thenComparingInt(DirectParameter::groupPosition)
                            .thenComparingInt(DirectParameter::parameterPosition)
                            .thenComparingLong(DirectParameter::parameterPk))
                    .orElse(null);
            Integer ordinal = primary == null ? null : primary.sourceTableOrdinal();
            result.add(new DirectRuleInstance(rule.ruleInstancePk, parentDocumentId,
                    rule.sourceRuleInstanceId, rule.ruleId, rule.ruleName, rule.categoryId,
                    rule.provenance, ordinal == null ? null : tableByOrdinal.get(ordinal), ordinal,
                    List.copyOf(rule.parameterGroups), List.copyOf(rule.parameters)));
        }
        return List.copyOf(result);
    }

    private static int parameterPriority(DirectParameter value) {
        String role = normalize(value.parameterRole());
        if (role.contains("target") || "cell".equals(role) || "answer".equals(role)) return 0;
        if (role.contains("reference")) return 1;
        if (role.contains("source")) return 2;
        return 3;
    }

    private static String providedValueJson(String rawParameterJson, String fallback) {
        if (rawParameterJson == null || rawParameterJson.isBlank()) return fallback;
        try {
            var parameter = MAPPER.readTree(rawParameterJson);
            var provided = parameter.get("providedValue");
            return provided == null || provided.isMissingNode()
                    ? fallback : MAPPER.writeValueAsString(provided);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static Long nullableLong(ResultSet rows, int index) throws Exception {
        long value = rows.getLong(index);
        return rows.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rows, int index) throws Exception {
        int value = rows.getInt(index);
        return rows.wasNull() ? null : value;
    }

    private static final class MutableRule {
        final long ruleInstancePk;
        final long parentDocumentId;
        final String sourceRuleInstanceId;
        final String ruleId;
        final String ruleName;
        final String categoryId;
        final String provenance;
        final List<DirectParameterGroup> parameterGroups = new ArrayList<>();
        final List<DirectParameter> parameters = new ArrayList<>();

        MutableRule(long ruleInstancePk, long parentDocumentId, String sourceRuleInstanceId,
                String ruleId, String ruleName, String categoryId, String provenance) {
            this.ruleInstancePk = ruleInstancePk;
            this.parentDocumentId = parentDocumentId;
            this.sourceRuleInstanceId = sourceRuleInstanceId;
            this.ruleId = ruleId;
            this.ruleName = ruleName;
            this.categoryId = categoryId;
            this.provenance = provenance;
        }
    }
}
