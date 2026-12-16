package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: reads the placements of one matcher run from the run database into the shape the packet builder expects.
 * Place: the reading half of the Studio's RuntimeInheritanceEngine (placements, parameters), minus target coordinates.
 * Contract: only a SUCCEEDED run with exactly one document is read; the target's answer key is never involved.
 * Verification: PlacementReaderTest.
 */
public final class PlacementReader {

    private final ObjectMapper mapper;

    public PlacementReader(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public RunView read(Connection run, String runId) throws Exception {
        String targetCode;
        String buildId;
        Long parentDocumentId;
        String sourceMode;
        try (PreparedStatement statement = run.prepareStatement("""
                SELECT i.status, i.reference_build_id, i.configuration_json, d.document_code, d.parent_document_id, d.status
                FROM run_inheritance i
                LEFT JOIN run_document d ON d.inheritance_run_id=i.inheritance_run_id
                WHERE i.inheritance_run_id=?""")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Unknown run " + runId);
                if (!"SUCCEEDED".equals(rows.getString(1)) || !"SUCCEEDED".equals(rows.getString(6))) {
                    throw new IllegalStateException("Run " + runId + " did not succeed (run " + rows.getString(1)
                            + ", document " + rows.getString(6) + ")");
                }
                buildId = rows.getString(2);
                targetCode = rows.getString(4);
                long parent = rows.getLong(5);
                parentDocumentId = rows.wasNull() ? null : parent;
                sourceMode = json(rows.getString(3)).path("parentDecisionMode").asText(null);
                if (rows.next()) throw new IllegalStateException("Run " + runId + " holds more than one document");
            }
        }
        if (parentDocumentId == null) throw new IllegalStateException("Run " + runId + " has no parent document");

        Map<Long, ObjectNode> placements = new LinkedHashMap<>();
        try (PreparedStatement statement = run.prepareStatement("""
                SELECT proposal_pk,rule_id,source_rule_instance_id,raw_proposal_json,provenance_json
                FROM run_rule_proposal WHERE inheritance_run_id=? ORDER BY proposal_pk""")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    JsonNode raw = json(rows.getString(4));
                    JsonNode provenance = json(rows.getString(5));
                    ObjectNode placement = mapper.createObjectNode();
                    placement.put("proposalPk", rows.getLong(1));
                    String source = rows.getString(3);
                    if (source == null) source = text(raw, "sourceRuleInstanceId", text(provenance, "source_rule_instance", null));
                    placement.put("sourceRuleInstanceId", source);
                    placement.put("ruleId", rows.getString(2));
                    placement.put("ruleName", text(raw, "ruleName", rows.getString(2)));
                    placement.putArray("parameters");
                    placements.put(rows.getLong(1), placement);
                }
            }
        }
        try (PreparedStatement statement = run.prepareStatement("""
                SELECT proposal_pk,group_position,parameter_position,parameter_role,evidence_json,target_object_id,mapping_method,source_object_pk
                FROM run_parameter_mapping WHERE inheritance_run_id=? ORDER BY mapping_pk""")) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ObjectNode placement = placements.get(rows.getLong(1));
                    if (placement == null) continue;
                    JsonNode evidence = json(rows.getString(5));
                    JsonNode details = evidence.has("details") ? evidence.path("details") : evidence;
                    ObjectNode parameter = ((ArrayNode) placement.get("parameters")).addObject();
                    parameter.put("groupPosition", rows.getInt(2));
                    parameter.put("parameterPosition", rows.getInt(3));
                    parameter.put("repetitionIndex", details.path("repetitionIndex").asInt(0));
                    parameter.put("role", rows.getString(4));
                    parameter.put("sourceObjectId", text(details, "sourceCanonicalId", null));
                    parameter.put("targetObjectId", rows.getString(6));
                    parameter.set("alignmentEvidence", details.isObject() ? details : mapper.createObjectNode());
                    parameter.put("roleKind", ParameterRoles.kindOf(rows.getString(4)));
                    parameter.put("mappingMethod", rows.getString(7));
                    long sourcePk = rows.getLong(8);
                    if (rows.wasNull()) parameter.putNull("sourceObjectPk"); else parameter.put("sourceObjectPk", sourcePk);
                }
            }
        }
        ObjectNode root = mapper.createObjectNode();
        root.put("runId", runId);
        root.put("parentDocumentId", parentDocumentId);
        ArrayNode list = root.putArray("placements");
        placements.values().forEach(list::add);
        return new RunView(runId, targetCode, buildId, parentDocumentId, sourceMode, root);
    }

    private JsonNode json(String value) {
        try {
            return value == null || value.isBlank() ? mapper.createObjectNode() : mapper.readTree(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Invalid JSON in the run database", exception);
        }
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() || value.asText().isBlank() ? fallback : value.asText();
    }
}
