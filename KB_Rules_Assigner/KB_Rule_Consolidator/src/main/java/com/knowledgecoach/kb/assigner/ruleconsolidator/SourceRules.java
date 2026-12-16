package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Purpose: the KB source rules (raw rule JSON, parent landlord) an export needs, from the KB or from a stored copy.
 * Place: the copy is kept in the run database, so an assignment can be exported after its KB database is gone.
 * Contract: the KB is read-only; a stored copy is never replaced by a smaller one; a KB without the build is not read.
 * Verification: SourceRulesTest.
 */
public final class SourceRules {

    /** The parent's landlord URI (null when it has none) and the raw rules by source rule instance id. */
    public record Data(String landlord, Map<String, JsonNode> rules) {}

    /** Gives an export its source rules for the KB build and parent document a run used. */
    @FunctionalInterface
    public interface Loader {
        Data load(String runId, String buildId, long parentId, List<String> sourceIds) throws Exception;
    }

    private static final int CHUNK = 400;

    private SourceRules() {}

    /** Always reads the KB (the test and old behaviour). */
    public static Loader fromKb(KbDatabase kb, ObjectMapper mapper) {
        return (runId, buildId, parentId, ids) -> readKb(kb, mapper, buildId, parentId, ids);
    }

    /**
     * The stored copy first. Without one, or when the KB is given and the copy lacks a rule, the KB is read and the copy is
     * stored; with no KB and no copy the run cannot be exported.
     */
    public static Loader fromRunOrKb(RunDatabase run, KbDatabase kb, ObjectMapper mapper) {
        return (runId, buildId, parentId, ids) -> {
            Data stored = readRun(run, mapper, runId, ids);
            if (stored != null && (kb == null || stored.rules().keySet().containsAll(ids))) return stored;
            boolean kbHasBuild = kb != null && kb.builds().stream().anyMatch(b -> b.buildId().equals(buildId));
            if (!kbHasBuild) {
                if (stored != null) return stored;
                throw new IllegalStateException("Run " + runId + " has no stored copy of its KB source rules, and the KB database given "
                        + (kb == null ? "is missing" : "does not hold build " + buildId) + "; give the KB that holds build " + buildId + " once");
            }
            Data fresh = readKb(kb, mapper, buildId, parentId, ids);
            store(run, runId, buildId, parentId, fresh);
            Data now = readRun(run, mapper, runId, ids);
            return now != null ? now : fresh;
        };
    }

    /** Stores the source rules of the applied items of a consolidated result (the run's own copy). */
    public static void capture(RunDatabase run, KbDatabase kb, ObjectMapper mapper, JsonNode consolidated) throws Exception {
        JsonNode parent = consolidated.path("parentDocumentId");
        String buildId = consolidated.path("buildId").asText(null);
        if (parent.isNull() || parent.isMissingNode() || buildId == null) return;
        fromRunOrKb(run, kb, mapper).load(consolidated.path("runId").asText(), buildId, parent.asLong(), appliedSources(consolidated));
    }

    /** The distinct source rule instance ids of the applied items. */
    public static List<String> appliedSources(JsonNode consolidated) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode item : consolidated.path("items")) if (item.path("applied").asBoolean()) ids.add(item.path("sourceRuleInstanceId").asText());
        return new ArrayList<>(ids);
    }

    private static Data readKb(KbDatabase kb, ObjectMapper mapper, String buildId, long documentId, List<String> sourceIds) throws Exception {
        Map<String, JsonNode> rules = new HashMap<>();
        String landlord = null;
        try (Connection connection = kb.connect()) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT landlord_uri FROM ref_document WHERE build_id=? AND document_id=?")) {
                statement.setString(1, buildId);
                statement.setLong(2, documentId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (rows.next()) landlord = rows.getString(1);
                }
            }
            List<String> ids = new ArrayList<>(new LinkedHashSet<>(sourceIds));
            for (int from = 0; from < ids.size(); from += CHUNK) {
                List<String> part = ids.subList(from, Math.min(ids.size(), from + CHUNK));
                String marks = String.join(",", Collections.nCopies(part.size(), "?"));
                try (PreparedStatement statement = connection.prepareStatement("SELECT source_rule_instance_id,raw_rule_json FROM ref_rule_instance "
                        + "WHERE build_id=? AND document_id=? AND source_rule_instance_id IN (" + marks + ")")) {
                    statement.setString(1, buildId);
                    statement.setLong(2, documentId);
                    for (int i = 0; i < part.size(); i++) statement.setString(3 + i, part.get(i));
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) rules.put(rows.getString(1), mapper.readTree(rows.getString(2)));
                    }
                }
            }
        }
        return new Data(landlord, rules);
    }

    /** Null when the run has no stored copy; otherwise the stored landlord and the stored rules among the asked ids. */
    private static Data readRun(RunDatabase run, ObjectMapper mapper, String runId, List<String> sourceIds) throws Exception {
        Map<String, JsonNode> rules = new HashMap<>();
        try (Connection connection = run.connect()) {
            String landlord;
            try (PreparedStatement statement = connection.prepareStatement("SELECT landlord_uri FROM run_source_document WHERE inheritance_run_id=?")) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) return null;
                    landlord = rows.getString(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT source_rule_instance_id,raw_rule_json FROM run_source_rule WHERE inheritance_run_id=?")) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) if (sourceIds.contains(rows.getString(1))) rules.put(rows.getString(1), mapper.readTree(rows.getString(2)));
                }
            }
            return new Data(landlord, rules);
        }
    }

    /** Adds what the KB gave; stored rules stay, and a read that found nothing (a wrong KB) stores nothing. */
    private static void store(RunDatabase run, String runId, String buildId, long parentId, Data data) throws SQLException {
        if (data.landlord() == null && data.rules().isEmpty()) return;
        try (Connection connection = run.connect()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement("INSERT OR IGNORE INTO run_source_document"
                        + "(inheritance_run_id,reference_build_id,parent_document_id,landlord_uri,captured_at) VALUES(?,?,?,?,?)")) {
                    statement.setString(1, runId);
                    statement.setString(2, buildId);
                    statement.setLong(3, parentId);
                    statement.setString(4, data.landlord());
                    statement.setString(5, Instant.now().toString());
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT OR IGNORE INTO run_source_rule(inheritance_run_id,source_rule_instance_id,raw_rule_json) VALUES(?,?,?)")) {
                    for (Map.Entry<String, JsonNode> rule : data.rules().entrySet()) {
                        statement.setString(1, runId);
                        statement.setString(2, rule.getKey());
                        statement.setString(3, rule.getValue().toString());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
        }
    }
}
