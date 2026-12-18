package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: reads a run's pass 1 and 2 judgement jobs: decisions, item sources, pass 1 parameters, extension packets.
 * Place: the consolidator's only input; it reads the tables the matcher wrote and never calls the matcher's classes.
 * Contract: read-only; takes the latest attempt of a job's document; fingerprints come from the run's proposals.
 * Verification: ConsolidatorTest.
 */
public final class DecisionReader {

    /** The one document a job judged, with the KB parent and build its run used. */
    public record Judged(String documentCode, String runId, Long parentDocumentId, String buildId) {}

    private final RunDatabase database;
    private final ObjectMapper mapper;

    public DecisionReader(RunDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    /** The newest job of a pass kind for a run that finished without a failed document; an extension job must extend baseJobId. */
    public String latestJobId(String runId, String passKind, String baseJobId) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT j.job_id FROM judgement_job j JOIN judgement_document d ON d.job_id=j.job_id
                WHERE d.run_id=? AND j.pass_kind=? AND j.status='DONE'
                  AND (? IS NULL OR j.base_job_id=?)
                ORDER BY j.created_at DESC, j.job_id DESC LIMIT 1""")) {
            p.setString(1, runId);
            p.setString(2, passKind);
            p.setString(3, baseJobId);
            p.setString(4, baseJobId);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    public Judged judged(String jobId) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT d.document_code, d.run_id, d.parent_document_id, i.reference_build_id, d.status
                FROM judgement_document d LEFT JOIN run_inheritance i ON i.inheritance_run_id=d.run_id
                WHERE d.job_id=? AND d.attempt=(SELECT MAX(attempt) FROM judgement_document x WHERE x.job_id=d.job_id AND x.document_code=d.document_code)
                ORDER BY d.document_code""")) {
            p.setString(1, jobId);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Unknown judgement job " + jobId);
                if (!"DONE".equals(r.getString(5))) {
                    throw new IllegalStateException("The judgement of " + r.getString(1) + " in job " + jobId + " did not finish (" + r.getString(5) + ")");
                }
                long parent = r.getLong(3);
                Judged judged = new Judged(r.getString(1), r.getString(2), r.wasNull() ? null : parent, r.getString(4));
                if (r.next()) throw new IllegalStateException("Job " + jobId + " judged more than one document");
                return judged;
            }
        }
    }

    /** Decisions in item order with usable and flags folded in, as the matcher stored them. */
    public List<ObjectNode> decisions(String jobId, String code) throws Exception {
        List<ObjectNode> out = new ArrayList<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT usable, flags_json, decision_json FROM judgement_decision
                WHERE job_id=? AND document_code=? AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)
                ORDER BY item_id""")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setString(3, jobId);
            p.setString(4, code);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode decision = (ObjectNode) mapper.readTree(r.getString(3));
                    decision.put("usable", r.getInt(1) == 1);
                    decision.set("flags", mapper.readTree(r.getString(2)));
                    out.add(decision);
                }
            }
        }
        return out;
    }

    /** Item id to the KB rule instance id it was copied from. */
    public Map<String, String> itemSources(String jobId, String code) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT item_id, source_rule_instance_id FROM judgement_item_source
                WHERE job_id=? AND document_code=? AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)
                ORDER BY item_id""")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setString(3, jobId);
            p.setString(4, code);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.put(r.getString(1), r.getString(2));
            }
        }
        return out;
    }

    /**
     * KB rule instance id to the input values it carries (answer choices, preset values) and the objects of other forms it
     * points at, as one comparable text. Two instances of one rule on the same cells that differ in these are different rules,
     * not duplicates; absent when there are none.
     */
    public Map<String, String> valueFingerprints(String runId) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT source_rule_instance_id, raw_proposal_json FROM run_rule_proposal
                WHERE inheritance_run_id=? AND source_rule_instance_id IS NOT NULL""")) {
            p.setString(1, runId);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    String fingerprint = fingerprintOf(mapper.readTree(r.getString(2)));
                    if (!fingerprint.isEmpty()) out.putIfAbsent(r.getString(1), fingerprint);
                }
            }
        }
        return out;
    }

    /** The input values and the other-form sources of a proposal's parameter mappings, by group, parameter and repetition. */
    String fingerprintOf(JsonNode proposal) {
        java.util.TreeSet<String> parts = new java.util.TreeSet<>();
        for (JsonNode mapping : proposal.path("parameterMappings")) {
            String position = mapping.path("groupPosition").asInt() + "." + mapping.path("parameterPosition").asInt() + "."
                    + mapping.path("repetitionIndex").asInt();
            JsonNode parsed = mapper.createObjectNode();
            String value = mapping.path("targetValueJson").asText("");
            if (!value.isBlank()) {
                try {
                    parsed = mapper.readTree(value);
                } catch (Exception ignored) {
                    // an unreadable value adds nothing to the fingerprint
                }
            }
            if ("PRESERVE_EXTERNAL_REFERENCE".equals(mapping.path("method").asText())) {
                String source = parsed.path("objectId").asText(mapping.path("targetObjectId").asText(""));
                if (!source.isEmpty()) parts.add(position + "=ref:" + source);
            }
            JsonNode input = parsed.path("inputValue");
            if (!input.isMissingNode() && !input.isNull()) parts.add(position + "=" + input);
        }
        return String.join("|", parts);
    }

    /** Candidate id to the candidate (with its examples) from the extension packets of a job. */
    public Map<String, JsonNode> extensionCandidates(String jobId, String code) throws Exception {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (JsonNode packet : packets(jobId, code)) {
            for (JsonNode candidate : packet.path("candidates")) out.put(candidate.path("candId").asText(), candidate);
        }
        return out;
    }

    /** The references from the run's rules into other KB forms and where the matcher found them in the title, in a stable order. */
    public List<ObjectNode> foreignReferences(String runId) throws SQLException {
        List<ObjectNode> out = new ArrayList<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT kb_landlord_uri, kb_object_id, kb_document_id, kb_form_code, object_type, kb_table, kb_row, kb_cell,
                       roles, sibling_code, sibling_object_id, sibling_table, sibling_row, sibling_cell, score, status, detail
                FROM run_foreign_reference WHERE inheritance_run_id=? ORDER BY kb_form_code, kb_landlord_uri, kb_object_id""")) {
            p.setString(1, runId);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode o = mapper.createObjectNode();
                    o.put("kbLandlord", r.getString(1));
                    o.put("kbObjectId", r.getString(2));
                    o.put("kbDocumentId", r.getLong(3));
                    put(o, "kbFormCode", r.getString(4));
                    put(o, "objectType", r.getString(5));
                    ObjectNode kb = o.putObject("kbAt");
                    putInt(kb, "T", r, 6);
                    putInt(kb, "R", r, 7);
                    putInt(kb, "C", r, 8);
                    var roles = o.putArray("roles");
                    for (String role : r.getString(9).split(",")) if (!role.isEmpty()) roles.add(role);
                    put(o, "siblingCode", r.getString(10));
                    put(o, "siblingObjectId", r.getString(11));
                    ObjectNode sibling = o.putObject("siblingAt");
                    putInt(sibling, "T", r, 12);
                    putInt(sibling, "R", r, 13);
                    putInt(sibling, "C", r, 14);
                    double score = r.getDouble(15);
                    if (r.wasNull()) o.putNull("score"); else o.put("score", score);
                    o.put("status", r.getString(16));
                    put(o, "detail", r.getString(17));
                    out.add(o);
                }
            }
        }
        return out;
    }

    private static void put(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field); else node.put(field, value);
    }

    private static void putInt(ObjectNode node, String field, ResultSet r, int index) throws SQLException {
        int value = r.getInt(index);
        if (r.wasNull()) node.putNull(field); else node.put(field, value);
    }

    /** Item id to the location parameters (key, role, KB control) of the items in the pass 1 packets of a job. */
    public Map<String, List<JsonNode>> placementParameters(String jobId, String code) throws Exception {
        Map<String, List<JsonNode>> out = new LinkedHashMap<>();
        for (JsonNode packet : packets(jobId, code)) {
            for (JsonNode item : packet.path("items")) {
                List<JsonNode> locations = new ArrayList<>();
                item.path("locationParameters").forEach(locations::add);
                out.putIfAbsent(item.path("itemId").asText(), locations);
            }
        }
        return out;
    }

    /** The packets of the finished chunks of a job's latest attempt for the document. */
    private List<JsonNode> packets(String jobId, String code) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT packet_json FROM judgement_chunk
                WHERE job_id=? AND document_code=? AND status='DONE'
                  AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)
                ORDER BY chunk_name""")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setString(3, jobId);
            p.setString(4, code);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(mapper.readTree(r.getString(1)));
            }
        }
        return out;
    }
}
