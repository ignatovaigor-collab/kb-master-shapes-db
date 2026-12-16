package com.knowledgecoach.kb.studio.assign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LlmCallLogTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static void run(Statement s, String id) throws Exception {
        s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind, prompt_version, model, effort)"
                + " VALUES('" + id + "','DONE','2026-12-11T10:00:00Z','PLACEMENT','kz-2','gpt-test','low')");
        s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status) VALUES('" + id + "','X-1',1,'run-1','DONE')");
    }

    private static void chunk(Statement s, String job, String name, String status, String packet, String response) throws Exception {
        s.execute("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status, tries, packet_json, response_json)"
                + " VALUES('" + job + "','X-1',1,'" + name + "','" + status + "',2,'" + packet + "','" + response + "')");
    }

    private static void attempt(Statement s, String job, String chunk, int tryNo, String outcome, String response) throws Exception {
        s.execute("INSERT INTO judgement_attempt(job_id, document_code, attempt, chunk_name, try_no, started_at, latency_ms, http_status, outcome, response_json)"
                + " VALUES('" + job + "','X-1',1,'" + chunk + "'," + tryNo + ",'2026-12-11T10:00:01Z',7,200,'" + outcome + "'," + response + ")");
    }

    @Test
    void aNewRunListsItsPacketsWithEveryTryAndKeepsTheRequestParts(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase.open(file);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            run(s, "p-1");
            s.execute("INSERT INTO judgement_job_request VALUES('p-1','SYSTEM TEXT','Document X-1. PACKET:\n','final_judgement','{\"type\":\"object\"}',"
                    + "'{\"model\":\"gpt-test\",\"reasoning_effort\":\"low\"}','2026-12-11T10:00:00Z')");
            chunk(s, "p-1", "c10", "DONE", "{\"items\":[1]}", "{\"ok\":1}");
            chunk(s, "p-1", "c2", "SPLIT", "{\"items\":[1,2]}", "{}");
            chunk(s, "p-1", "c2a", "DONE", "{\"items\":[1]}", "{}");
            attempt(s, "p-1", "c2", 1, "INVALID", "'{\"bad\":1}'");
            attempt(s, "p-1", "c2a", 1, "OK", "'{}'");
            attempt(s, "p-1", "c11", 1, "HTTP_ERROR", "NULL");
        }

        ObjectNode list = LlmCallLog.list(file, "run-1", MAPPER);
        ObjectNode pass = (ObjectNode) list.path("passes").path("PLACEMENT");
        assertTrue(pass.path("exact").asBoolean());
        assertEquals("gpt-test", pass.path("params").path("model").asText());
        assertEquals("final_judgement", pass.path("schemaName").asText());
        assertEquals(4, pass.path("packets").size());
        assertEquals("c2", pass.path("packets").path(0).path("chunk").asText(), "natural order: c2 before c10");
        assertEquals("c2a", pass.path("packets").path(1).path("chunk").asText());
        assertEquals("c2", pass.path("packets").path(1).path("parent").asText());
        assertEquals("RUNNING", pass.path("packets").path(3).path("status").asText(), "a packet with tries but no result yet is running");
        assertEquals("INVALID", pass.path("packets").path(0).path("attempts").path(0).path("outcome").asText());
        assertFalse(pass.path("packets").path(0).path("attempts").path(0).has("response"), "the list carries no raw answers");

        ObjectNode detail = LlmCallLog.detail(file, "run-1", "PLACEMENT", "c2", MAPPER);
        assertTrue(detail.path("exact").asBoolean());
        assertEquals("Document X-1. PACKET:\n", detail.path("request").path("userMessagePrefix").asText());
        assertEquals(2, detail.path("request").path("packet").path("items").size());
        assertEquals(1, detail.path("attempts").path(0).path("response").path("bad").asInt());
        assertEquals("SYSTEM TEXT", LlmCallLog.systemPrompt(file, "run-1", "PLACEMENT", MAPPER).path("text").asText());
        assertFalse(detail.toString().contains("api-key") || detail.toString().contains("endpoint"));
    }

    @Test
    void aRunFromBeforeTheCallLogIsReconstructedAndMarkedNotExact(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase.open(file);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            run(s, "p-old");
            chunk(s, "p-old", "c1", "DONE", "{\"items\":[1]}", "{\"decisions\":[]}");
        }

        ObjectNode pass = (ObjectNode) LlmCallLog.list(file, "run-1", MAPPER).path("passes").path("PLACEMENT");
        assertFalse(pass.path("exact").asBoolean());
        assertEquals(0, pass.path("packets").path(0).path("attempts").size());
        ObjectNode detail = LlmCallLog.detail(file, "run-1", "PLACEMENT", "c1", MAPPER);
        assertFalse(detail.path("exact").asBoolean());
        assertTrue(detail.path("request").path("userMessagePrefix").asText().startsWith("Document X-1. Decide every item"));
        assertEquals("gpt-test", detail.path("request").path("params").path("model").asText());
        assertTrue(detail.path("final").path("response").has("decisions"));
        assertTrue(LlmCallLog.systemPrompt(file, "run-1", "PLACEMENT", MAPPER).path("text").isNull());
    }

    @Test
    void unknownPassesPacketsAndMissingDatabasesGiveEmptyAnswers(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        assertEquals(0, LlmCallLog.list(file, "run-1", MAPPER).path("passes").size());
        assertNull(LlmCallLog.detail(file, "run-1", "PLACEMENT", "c1", MAPPER));
        RunDatabase.open(file);
        assertEquals(0, LlmCallLog.list(file, "run-1", MAPPER).path("passes").size());
        assertNull(LlmCallLog.detail(file, "run-1", "EXTENSION", "c1", MAPPER));
        assertEquals(0, LlmCallLog.list(file, null, MAPPER).path("passes").size());
    }
}
