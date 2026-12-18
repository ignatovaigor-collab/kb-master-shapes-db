package com.knowledgecoach.kb.studio.assign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.sqlite.SQLiteConfig;

/**
 * Purpose: how far the model passes of one run have come, read from the run database while the assigner writes it.
 * Place: used by AssignService for the Assign screen's progress and, as time and tokens, for the results summary.
 * Contract: read-only; a missing, locked or unreadable database gives an empty answer, because progress is only a view.
 * Verification: RunProgressTest.
 */
final class RunProgress {

    private static final String SQL = """
            SELECT j.pass_kind, j.job_id, j.status, d.status, d.items, d.chunks_total, d.chunks_done, d.started_at, d.finished_at,
                   (SELECT COALESCE(SUM(c.prompt_tokens), 0) FROM judgement_chunk c
                     WHERE c.job_id = d.job_id AND c.document_code = d.document_code AND c.attempt = d.attempt),
                   (SELECT COALESCE(SUM(c.completion_tokens), 0) FROM judgement_chunk c
                     WHERE c.job_id = d.job_id AND c.document_code = d.document_code AND c.attempt = d.attempt),
                   (SELECT COUNT(*) FROM judgement_chunk c
                     WHERE c.job_id = d.job_id AND c.document_code = d.document_code AND c.attempt = d.attempt AND c.status <> 'DONE'),
                   (SELECT json_array_length(json_extract(c.packet_json, '$.ruleIndex')) FROM judgement_chunk c
                     WHERE c.job_id = d.job_id AND c.document_code = d.document_code AND c.attempt = d.attempt AND json_valid(c.packet_json) LIMIT 1)
              FROM judgement_document d JOIN judgement_job j ON j.job_id = d.job_id
             WHERE d.run_id = ?
             ORDER BY j.created_at, d.attempt""";

    private RunProgress() {
    }

    /** Seconds from the first pass start to the last pass end of a progress answer's passes; null when none has both times. */
    static Long elapsedSeconds(JsonNode passes) {
        Instant first = null;
        Instant last = null;
        try {
            for (JsonNode pass : passes) {
                if (pass.hasNonNull("startedAt")) {
                    Instant start = instant(pass.path("startedAt").asText());
                    if (first == null || start.isBefore(first)) first = start;
                }
                if (pass.hasNonNull("finishedAt")) {
                    Instant end = instant(pass.path("finishedAt").asText());
                    if (last == null || end.isAfter(last)) last = end;
                }
            }
        } catch (DateTimeException e) {
            return null;
        }
        return first == null || last == null ? null : Math.max(0, Duration.between(first, last).getSeconds());
    }

    /** A time the assigner stored: UTC, with or without a trailing Z. */
    private static Instant instant(String text) {
        return text.endsWith("Z") ? Instant.parse(text) : LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
    }

    /** {runId, passes: {PLACEMENT|EXTENSION|SUGGESTION|MARKUP: the latest job of that pass}}; a pass that has not started is absent. */
    static ObjectNode read(Path runDb, String runId, ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode().put("runId", runId);
        ObjectNode passes = out.putObject("passes");
        if (runId == null || !Files.isRegularFile(runDb)) return out;
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(3000);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + runDb, config.toProperties());
             PreparedStatement statement = connection.prepareStatement(SQL)) {
            statement.setString(1, runId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ObjectNode pass = mapper.createObjectNode();
                    pass.put("jobId", rows.getString(2));
                    pass.put("status", rows.getString(3));
                    pass.put("documentStatus", rows.getString(4));
                    pass.put("items", rows.getInt(5));
                    pass.put("chunksTotal", rows.getInt(6));
                    pass.put("chunksDone", rows.getInt(7));
                    pass.put("startedAt", rows.getString(8));
                    pass.put("finishedAt", rows.getString(9));
                    pass.put("promptTokens", rows.getLong(10));
                    pass.put("completionTokens", rows.getLong(11));
                    pass.put("chunksFailed", rows.getInt(12));
                    int offered = rows.getInt(13);
                    if (!rows.wasNull()) pass.put("rulesOffered", offered);
                    passes.set(rows.getString(1), pass);
                }
            }
            try (PreparedStatement count = connection.prepareStatement("SELECT COUNT(*) FROM run_rule_proposal WHERE inheritance_run_id = ?")) {
                count.setString(1, runId);
                try (ResultSet one = count.executeQuery()) {
                    if (one.next() && one.getInt(1) > 0) out.putObject("match").put("proposals", one.getInt(1));
                }
            }
        } catch (SQLException e) {
            passes.removeAll();
        }
        return out;
    }
}
