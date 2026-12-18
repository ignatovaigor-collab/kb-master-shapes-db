package com.knowledgecoach.kb.studio.assign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunProgressTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static void job(Statement s, String id, String pass, String created, String status) throws Exception {
        s.execute("INSERT INTO judgement_job(job_id, status, created_at, pass_kind) VALUES('" + id + "','" + status + "','" + created + "','" + pass + "')");
    }

    private static void document(Statement s, String job, String run, String status, int items, int total, int done) throws Exception {
        s.execute("INSERT INTO judgement_document(job_id, document_code, attempt, run_id, status, items, chunks_total, chunks_done, started_at, finished_at)"
                + " VALUES('" + job + "','X-1',1,'" + run + "','" + status + "'," + items + "," + total + "," + done + ",'2026-12-11T10:00:00.000','2026-12-11T10:00:42.000')");
    }

    private static void chunk(Statement s, String job, String name, String status, int in, int out) throws Exception {
        chunk(s, job, name, status, in, out, null);
    }

    private static void chunk(Statement s, String job, String name, String status, int in, int out, String packet) throws Exception {
        s.execute("INSERT INTO judgement_chunk(job_id, document_code, attempt, chunk_name, status, prompt_tokens, completion_tokens, packet_json)"
                + " VALUES('" + job + "','X-1',1,'" + name + "','" + status + "'," + in + "," + out + "," + (packet == null ? "NULL" : "'" + packet + "'") + ")");
    }

    @Test
    void theElapsedTimeRunsFromTheFirstPassStartToTheLastPassEnd() throws Exception {
        var passes = MAPPER.readTree("{\"PLACEMENT\":{\"startedAt\":\"2026-12-17T21:00:14.5Z\",\"finishedAt\":\"2026-12-17T21:05:16.4Z\"},"
                + "\"MARKUP\":{\"startedAt\":\"2026-12-17T21:07:16.1Z\",\"finishedAt\":\"2026-12-17T21:09:26.3Z\"}}");

        assertEquals(551L, RunProgress.elapsedSeconds(passes));
        assertEquals(60L, RunProgress.elapsedSeconds(MAPPER.readTree(
                "{\"PLACEMENT\":{\"startedAt\":\"2026-12-11T10:00:00.000\",\"finishedAt\":\"2026-12-11T10:01:00.000\"}}")), "a time without Z is UTC");
        org.junit.jupiter.api.Assertions.assertNull(RunProgress.elapsedSeconds(MAPPER.createObjectNode()));
        org.junit.jupiter.api.Assertions.assertNull(RunProgress.elapsedSeconds(MAPPER.readTree("{\"PLACEMENT\":{\"startedAt\":\"2026-12-11T10:00:00.000\"}}")));
        org.junit.jupiter.api.Assertions.assertNull(RunProgress.elapsedSeconds(MAPPER.readTree("{\"PLACEMENT\":{\"startedAt\":\"not a time\",\"finishedAt\":\"x\"}}")));
    }

    @Test
    void theLatestJobOfEachPassOfThisRunIsReported(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase.open(file);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            job(s, "p-old", "PLACEMENT", "2026-12-11T09:00:00Z", "DONE");
            document(s, "p-old", "run-1", "DONE", 5, 1, 1);
            job(s, "p-new", "PLACEMENT", "2026-12-11T10:00:00Z", "RUNNING");
            document(s, "p-new", "run-1", "RUNNING", 62, 3, 2);
            chunk(s, "p-new", "c1", "DONE", 1000, 200);
            chunk(s, "p-new", "c2", "DONE", 2000, 300);
            chunk(s, "p-new", "c3", "FAILED", 0, 0);
            job(s, "s-1", "SUGGESTION", "2026-12-11T10:05:00Z", "DONE");
            document(s, "s-1", "run-1", "DONE", 1, 1, 1);
            chunk(s, "s-1", "s1", "DONE", 10, 5, "{\"ruleIndex\":[{\"ruleId\":\"A\"},{\"ruleId\":\"B\"},{\"ruleId\":\"C\"}]}");
            job(s, "other", "PLACEMENT", "2026-12-11T11:00:00Z", "DONE");
            document(s, "other", "run-2", "DONE", 9, 9, 9);
        }

        ObjectNode result = RunProgress.read(file, "run-1", MAPPER);

        assertEquals("run-1", result.path("runId").asText());
        ObjectNode placement = (ObjectNode) result.path("passes").path("PLACEMENT");
        assertEquals("p-new", placement.path("jobId").asText(), "the later job of the pass wins");
        assertEquals(62, placement.path("items").asInt());
        assertEquals(3, placement.path("chunksTotal").asInt());
        assertEquals(2, placement.path("chunksDone").asInt());
        assertEquals(1, placement.path("chunksFailed").asInt());
        assertEquals(3000, placement.path("promptTokens").asLong());
        assertEquals(500, placement.path("completionTokens").asLong());
        assertEquals("DONE", result.path("passes").path("SUGGESTION").path("status").asText());
        assertEquals(3, result.path("passes").path("SUGGESTION").path("rulesOffered").asInt(), "the rule types the model was offered");
        assertFalse(placement.has("rulesOffered"), "only a packet with a rule index says how many were offered");
        assertFalse(result.path("passes").has("EXTENSION"), "a pass that has not started is absent");
        assertEquals(2, result.path("passes").size(), "another run's jobs are not mixed in");
    }

    @Test
    void theMatchStageReportsHowManyPlacementsItProposedForThisRun(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runs.db");
        RunDatabase.open(file);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('run-1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'run-1','b1','X-1',5,'SUCCEEDED')");
            for (int pk = 10; pk <= 12; pk++) {
                s.executeUpdate("INSERT INTO run_rule_proposal(proposal_pk,inheritance_run_id,reference_build_id,run_document_id,rule_id,"
                        + "placement_method,decision,provenance_json,raw_proposal_json) VALUES (" + pk + ",'run-1','b1',1,'R1','DIRECT_LINEAGE','HUMAN_REVIEW','{}','{}')");
            }
        }

        assertEquals(3, RunProgress.read(file, "run-1", MAPPER).path("match").path("proposals").asInt());
        assertFalse(RunProgress.read(file, "run-2", MAPPER).has("match"), "nothing is said before the match has run");
    }

    @Test
    void aMissingDatabaseOrRunGivesAnEmptyAnswerAndCreatesNothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("none.db");

        assertEquals(0, RunProgress.read(file, "run-1", MAPPER).path("passes").size());
        assertFalse(Files.exists(file));
        assertEquals(0, RunProgress.read(file, null, MAPPER).path("passes").size());

        RunDatabase.open(dir.resolve("runs.db"));
        assertTrue(RunProgress.read(dir.resolve("runs.db"), "unknown", MAPPER).path("passes").isEmpty());
    }

    @Test
    void anUnreadableFileGivesAnEmptyAnswer(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bad.db");
        Files.writeString(file, "this is not a database");

        assertEquals(0, RunProgress.read(file, "run-1", MAPPER).path("passes").size());
    }
}
