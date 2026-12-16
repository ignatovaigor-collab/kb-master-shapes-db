package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: stores judgement jobs, documents, chunks, call attempts, decisions and item sources in the run database.
 * Place: the Studio's JudgementStore moved onto the run database; the tables are linked to the run they judge.
 * Contract: every call opens a short-lived WAL connection, so worker threads can write at the same time.
 * Verification: JudgementRunnerTest.
 */
public final class JudgementStore {
    private final RunDatabase database;
    private final ObjectMapper mapper;

    public JudgementStore(RunDatabase database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    private static String now() { return Instant.now().toString(); }

    public void createJob(String jobId, String packageName, String promptVersion, String promptHash, String model, String effort,
            String passKind, String baseJobId) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO judgement_job(job_id,package_name,status,prompt_version,prompt_hash,model,effort,created_at,pass_kind,base_job_id) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            p.setString(1, jobId);
            p.setString(2, packageName);
            p.setString(3, "RUNNING");
            p.setString(4, promptVersion);
            p.setString(5, promptHash);
            p.setString(6, model);
            p.setString(7, effort);
            p.setString(8, now());
            p.setString(9, passKind);
            p.setString(10, baseJobId);
            p.executeUpdate();
        }
    }

    public void finishJob(String jobId, String status) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE judgement_job SET status=?, finished_at=? WHERE job_id=?")) {
            p.setString(1, status);
            p.setString(2, now());
            p.setString(3, jobId);
            p.executeUpdate();
        }
    }

    /** The parts of every request of a job that do not change: system prompt, user message start, schema and settings (never the key). */
    public void saveJobRequest(String jobId, PromptCatalog prompts, String userMessagePrefix, LlmSettings settings) throws SQLException {
        ObjectNode params = mapper.createObjectNode();
        params.put("model", settings.model());
        params.put("reasoning_effort", settings.reasoningEffort());
        params.put("max_completion_tokens", settings.maxCompletionTokens());
        params.put("strict", true);
        params.put("timeout_seconds", settings.timeoutSeconds());
        params.put("workers", settings.workers());
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO judgement_job_request(job_id,system_prompt,user_message_prefix,schema_name,schema_json,params_json,captured_at) VALUES(?,?,?,?,?,?,?)")) {
            p.setString(1, jobId);
            p.setString(2, prompts.systemPrompt());
            p.setString(3, userMessagePrefix);
            p.setString(4, prompts.schemaName());
            p.setString(5, prompts.schema().toString());
            p.setString(6, params.toString());
            p.setString(7, now());
            p.executeUpdate();
        }
    }

    /** One model call attempt of a chunk; the answer is the raw response body, null when no response came. */
    public record AttemptRecord(String jobId, String code, int attempt, String chunk, int tryNo, String startedAt, long latencyMs,
            int httpStatus, String requestId, String finishReason, int promptTokens, int completionTokens, int reasoningTokens,
            String outcome, String error, List<String> validationErrors, String responseJson) {}

    public void saveAttempt(AttemptRecord a) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                INSERT OR REPLACE INTO judgement_attempt(job_id,document_code,attempt,chunk_name,try_no,started_at,latency_ms,http_status,request_id,
                    finish_reason,prompt_tokens,completion_tokens,reasoning_tokens,outcome,error,validation_errors_json,response_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            p.setString(1, a.jobId());
            p.setString(2, a.code());
            p.setInt(3, a.attempt());
            p.setString(4, a.chunk());
            p.setInt(5, a.tryNo());
            p.setString(6, a.startedAt());
            p.setLong(7, a.latencyMs());
            p.setInt(8, a.httpStatus());
            p.setString(9, a.requestId());
            p.setString(10, a.finishReason());
            p.setInt(11, a.promptTokens());
            p.setInt(12, a.completionTokens());
            p.setInt(13, a.reasoningTokens());
            p.setString(14, a.outcome());
            p.setString(15, a.error());
            p.setString(16, a.validationErrors() == null || a.validationErrors().isEmpty() ? null : mapper.valueToTree(a.validationErrors()).toString());
            p.setString(17, a.responseJson());
            p.executeUpdate();
        }
    }

    public void putDocument(String jobId, String code, int attempt, String runId, Long parentId, String sourceMode, String status,
            int items, int chunksTotal, String message) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                INSERT INTO judgement_document(job_id,document_code,attempt,run_id,parent_document_id,source_mode,status,items,chunks_total,chunks_done,message,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,0,?,?)
                ON CONFLICT(job_id,document_code,attempt) DO UPDATE SET run_id=excluded.run_id, parent_document_id=excluded.parent_document_id,
                    source_mode=excluded.source_mode, status=excluded.status, items=excluded.items, chunks_total=excluded.chunks_total, message=excluded.message""")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setInt(3, attempt);
            p.setString(4, runId);
            if (parentId == null) p.setNull(5, java.sql.Types.INTEGER); else p.setLong(5, parentId);
            p.setString(6, sourceMode);
            p.setString(7, status);
            p.setInt(8, items);
            p.setInt(9, chunksTotal);
            p.setString(10, message);
            p.setString(11, now());
            p.executeUpdate();
        }
    }

    public void setDocumentStatus(String jobId, String code, int attempt, String status, String message) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE judgement_document SET status=?, message=?, finished_at=CASE WHEN ? IN ('DONE','FAILED','SKIPPED') THEN ? ELSE finished_at END WHERE job_id=? AND document_code=? AND attempt=?")) {
            p.setString(1, status);
            p.setString(2, message);
            p.setString(3, status);
            p.setString(4, now());
            p.setString(5, jobId);
            p.setString(6, code);
            p.setInt(7, attempt);
            p.executeUpdate();
        }
    }

    public void chunkDone(String jobId, String code, int attempt) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE judgement_document SET chunks_done = (SELECT COUNT(*) FROM judgement_chunk WHERE job_id=? AND document_code=? AND attempt=? AND status='DONE') WHERE job_id=? AND document_code=? AND attempt=?")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setInt(3, attempt);
            p.setString(4, jobId);
            p.setString(5, code);
            p.setInt(6, attempt);
            p.executeUpdate();
        }
    }

    public void addChunksTotal(String jobId, String code, int attempt, int delta) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "UPDATE judgement_document SET chunks_total = chunks_total + ? WHERE job_id=? AND document_code=? AND attempt=?")) {
            p.setInt(1, delta);
            p.setString(2, jobId);
            p.setString(3, code);
            p.setInt(4, attempt);
            p.executeUpdate();
        }
    }

    public boolean isChunkDone(String jobId, String code, int attempt, String chunk) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement(
                "SELECT 1 FROM judgement_chunk WHERE job_id=? AND document_code=? AND attempt=? AND chunk_name=? AND status='DONE'")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setInt(3, attempt);
            p.setString(4, chunk);
            try (ResultSet r = p.executeQuery()) {
                return r.next();
            }
        }
    }

    /** The KB rule instance behind each item id of one attempt. */
    public void saveItemSources(String jobId, String code, int attempt, Map<String, String> sources) throws SQLException {
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT OR REPLACE INTO judgement_item_source(job_id,document_code,attempt,item_id,source_rule_instance_id) VALUES(?,?,?,?,?)")) {
                for (Map.Entry<String, String> e : sources.entrySet()) {
                    p.setString(1, jobId);
                    p.setString(2, code);
                    p.setInt(3, attempt);
                    p.setString(4, e.getKey());
                    p.setString(5, e.getValue());
                    p.addBatch();
                }
                p.executeBatch();
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public record ChunkRecord(String jobId, String code, int attempt, String chunk, String packetHash, int items, String status,
            int tries, String finishReason, int promptTokens, int completionTokens, int reasoningTokens, long latencyMs,
            int httpStatus, String requestId, String error, String packetJson, String responseJson) {}

    public void saveChunk(ChunkRecord k, List<JudgementValidator.Checked> decisions) throws SQLException {
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement p = c.prepareStatement("""
                        INSERT OR REPLACE INTO judgement_chunk(job_id,document_code,attempt,chunk_name,packet_hash,items,status,tries,finish_reason,
                            prompt_tokens,completion_tokens,reasoning_tokens,latency_ms,http_status,request_id,error,packet_json,response_json,finished_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
                    p.setString(1, k.jobId());
                    p.setString(2, k.code());
                    p.setInt(3, k.attempt());
                    p.setString(4, k.chunk());
                    p.setString(5, k.packetHash());
                    p.setInt(6, k.items());
                    p.setString(7, k.status());
                    p.setInt(8, k.tries());
                    p.setString(9, k.finishReason());
                    p.setInt(10, k.promptTokens());
                    p.setInt(11, k.completionTokens());
                    p.setInt(12, k.reasoningTokens());
                    p.setLong(13, k.latencyMs());
                    p.setInt(14, k.httpStatus());
                    p.setString(15, k.requestId());
                    p.setString(16, k.error());
                    p.setString(17, k.packetJson());
                    p.setString(18, k.responseJson());
                    p.setString(19, now());
                    p.executeUpdate();
                }
                if (decisions != null) {
                    for (JudgementValidator.Checked d : decisions) {
                        JsonNode x = d.decision();
                        try (PreparedStatement p = c.prepareStatement("""
                                INSERT OR REPLACE INTO judgement_decision(job_id,document_code,attempt,chunk_name,item_id,rule_id,rule_name,verdict,strength,confidence,usable,flags_json,decision_json)
                                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
                            p.setString(1, k.jobId());
                            p.setString(2, k.code());
                            p.setInt(3, k.attempt());
                            p.setString(4, k.chunk());
                            p.setString(5, x.path("itemId").asText());
                            p.setString(6, x.path("ruleId").asText(null));
                            p.setString(7, x.path("ruleName").asText(null));
                            p.setString(8, x.path("verdict").asText());
                            p.setString(9, x.path("strength").asText(null));
                            p.setString(10, x.path("confidence").asText());
                            p.setInt(11, d.usable() ? 1 : 0);
                            p.setString(12, mapper.writeValueAsString(d.flags()));
                            p.setString(13, x.toString());
                            p.executeUpdate();
                        }
                    }
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                if (e instanceof SQLException sql) throw sql;
                throw new SQLException(e);
            }
        }
    }

    /** One summary per document of a job: status, chunk counts, tokens and the verdict counts of the latest attempt. */
    public ObjectNode job(String jobId) throws SQLException {
        try (Connection c = database.connect()) {
            ObjectNode out = mapper.createObjectNode();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT status,prompt_version,prompt_hash,model,effort,pass_kind,base_job_id FROM judgement_job WHERE job_id=?")) {
                p.setString(1, jobId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) return null;
                    out.put("jobId", jobId);
                    out.put("status", r.getString(1));
                    out.put("promptVersion", r.getString(2));
                    out.put("promptHash", r.getString(3));
                    out.put("model", r.getString(4));
                    out.put("effort", r.getString(5));
                    out.put("passKind", r.getString(6));
                    out.put("baseJobId", r.getString(7));
                }
            }
            ArrayNode docs = out.putArray("documents");
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT d.document_code, d.attempt, d.run_id, d.status, d.items, d.chunks_total, d.chunks_done, d.message,
                           (SELECT COALESCE(SUM(prompt_tokens),0) FROM judgement_chunk k WHERE k.job_id=d.job_id AND k.document_code=d.document_code AND k.attempt=d.attempt),
                           (SELECT COALESCE(SUM(completion_tokens),0) FROM judgement_chunk k WHERE k.job_id=d.job_id AND k.document_code=d.document_code AND k.attempt=d.attempt)
                    FROM judgement_document d
                    WHERE d.job_id=? AND d.attempt=(SELECT MAX(attempt) FROM judgement_document x WHERE x.job_id=d.job_id AND x.document_code=d.document_code)
                    ORDER BY d.document_code""")) {
                p.setString(1, jobId);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        ObjectNode d = docs.addObject();
                        d.put("documentCode", r.getString(1));
                        d.put("attempt", r.getInt(2));
                        d.put("runId", r.getString(3));
                        d.put("status", r.getString(4));
                        d.put("items", r.getInt(5));
                        d.put("chunksTotal", r.getInt(6));
                        d.put("chunksDone", r.getInt(7));
                        d.put("message", r.getString(8));
                        d.put("promptTokens", r.getLong(9));
                        d.put("completionTokens", r.getLong(10));
                    }
                }
            }
            for (JsonNode d : docs) {
                try (PreparedStatement p = c.prepareStatement("""
                        SELECT verdict, confidence, usable, COUNT(*) FROM judgement_decision
                        WHERE job_id=? AND document_code=? AND attempt=? GROUP BY verdict, confidence, usable""")) {
                    p.setString(1, jobId);
                    p.setString(2, d.path("documentCode").asText());
                    p.setInt(3, d.path("attempt").asInt());
                    ObjectNode counts = ((ObjectNode) d).putObject("counts");
                    try (ResultSet r = p.executeQuery()) {
                        while (r.next()) {
                            counts.put(r.getString(1), counts.path(r.getString(1)).asInt() + r.getInt(4));
                            if ("ASSIGN".equals(r.getString(1)) && "HIGH".equals(r.getString(2))) {
                                counts.put("ASSIGN_HIGH", counts.path("ASSIGN_HIGH").asInt() + r.getInt(4));
                            }
                            if (r.getInt(3) == 0) counts.put("UNUSABLE", counts.path("UNUSABLE").asInt() + r.getInt(4));
                        }
                    }
                }
            }
            return out;
        }
    }

    /** Decisions of the latest attempt in item order, with usable, flags and chunk added. */
    public List<ObjectNode> decisions(String jobId, String code) throws Exception {
        List<ObjectNode> out = new ArrayList<>();
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT chunk_name, usable, flags_json, decision_json FROM judgement_decision
                        WHERE job_id=? AND document_code=? AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)
                        ORDER BY item_id""")) {
            p.setString(1, jobId);
            p.setString(2, code);
            p.setString(3, jobId);
            p.setString(4, code);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ObjectNode d = (ObjectNode) mapper.readTree(r.getString(4));
                    d.put("usable", r.getInt(2) == 1);
                    d.set("flags", mapper.readTree(r.getString(3)));
                    d.put("chunk", r.getString(1));
                    out.add(d);
                }
            }
        }
        return out;
    }

    /** The packets of the DONE chunks of a document's latest attempt, in chunk order. */
    public List<JsonNode> chunkPackets(String jobId, String code) throws Exception {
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

    /** The newest finished job of a pass kind that judged a run, or null. */
    public String latestJobId(String runId, String passKind) throws SQLException {
        try (Connection c = database.connect(); PreparedStatement p = c.prepareStatement("""
                SELECT j.job_id FROM judgement_job j JOIN judgement_document d ON d.job_id=j.job_id
                WHERE d.run_id=? AND j.pass_kind=? AND j.status IN ('DONE','COMPLETED_WITH_ERRORS')
                ORDER BY j.created_at DESC, j.job_id DESC LIMIT 1""")) {
            p.setString(1, runId);
            p.setString(2, passKind);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    /** The stored item sources of a document's latest attempt, item id to KB rule instance id. */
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
}
