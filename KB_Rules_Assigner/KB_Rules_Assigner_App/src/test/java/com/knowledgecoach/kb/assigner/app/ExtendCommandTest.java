package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExtendCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path runDb;
    private Path dir;
    private JudgementStore store;

    /** A finished placement job of run r1 (document X-1) with three assigned rows of one rule, as pass 1 would leave it. */
    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        runDb = temp.resolve("runs.db");
        RunDatabase database = RunDatabase.open(runDb);
        store = new JudgementStore(database, MAPPER);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
        }
        StringBuilder items = new StringBuilder();
        for (int i = 1; i <= 4; i++) {
            if (i > 1) items.append(",");
            items.append("{\"itemId\":\"X-1-00").append(i).append("\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"locationParameters\":["
                    + "{\"key\":\"g1.p1.r0\",\"role\":\"Target\",\"kbAt\":{\"T\":1,\"R\":").append(i + 1).append(",\"C\":2},\"kbRowCells\":[\"\",\"s\"]}]}");
        }
        String packet = "{\"document\":{\"code\":\"X-1\",\"targetTablesOverview\":[{\"T\":1}]},\"targetTables\":[{\"T\":1,\"rows\":"
                + "[[\"Task\",\"Sign\"],[\"a\",\"\"],[\"b\",\"\"],[\"c\",\"\"],[\"d\",\"\"]]}],"
                + "\"kbSourceTables\":[{\"kbT\":1,\"rows\":[[\"Task\",\"Sign\"],[\"1\",\"\"],[\"2\",\"\"],[\"3\",\"\"],[\"4\",\"\"]]}],"
                + "\"targetDocumentComments\":[],\"ruleDefinitions\":{\"R1\":{\"name\":\"Sign off\"}},\"items\":[" + items + "]}";
        store.createJob("fj-base", "X-1 only", "kz-1", "h", "m", "e", "PLACEMENT", null);
        store.putDocument("fj-base", "X-1", 1, "r1", 5L, "CONFIRMED", "RUNNING", 4, 1, null);
        List<JudgementValidator.Checked> decisions = new java.util.ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            JsonNode d = MAPPER.readTree("{\"itemId\":\"X-1-00" + i + "\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"verdict\":\"ASSIGN\","
                    + "\"confidence\":\"HIGH\",\"placements\":[{\"key\":\"g1.p1.r0\",\"T\":1,\"R\":" + (i + 1) + ",\"C\":2}]}");
            decisions.add(new JudgementValidator.Checked(d, List.of(), true));
        }
        store.saveChunk(new JudgementStore.ChunkRecord("fj-base", "X-1", 1, "X-1_kz_chunk01", "hash", 4, "DONE", 1, "stop", 1, 1, 0, 1, 200,
                null, null, packet, "{}"), decisions);
        store.chunkDone("fj-base", "X-1", 1);
        store.setDocumentStatus("fj-base", "X-1", 1, "DONE", null);
        store.finishJob("fj-base", "DONE");
    }

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void packetsOnlyListsTheCandidatesAndWritesTheChunksWithoutAModelCall() throws Exception {
        assertEquals(0, run("extend", "--run-db", runDb.toString(), "--run-id", "r1", "--packets-only", "--out-dir", dir.resolve("out").toString()), err());
        assertTrue(out().contains("Extension candidates: 1 {Sign off=1}"), out());
        assertTrue(Files.isRegularFile(dir.resolve("out").resolve("r1").resolve("extension").resolve("X-1_ext_chunk01.json")));
        assertEquals(null, store.latestJobId("r1", "EXTENSION"));
    }

    @Test
    void aDocumentWithoutCandidatesEndsQuietlyAndMakesNoJob() throws Exception {
        assertEquals(0, run("extend", "--run-db", runDb.toString(), "--run-id", "r1", "--min-kb-rows", "9", "--packets-only",
                "--out-dir", dir.resolve("out").toString()), err());
        assertTrue(out().contains("Extension candidates: 0"), out());
        assertFalse(out().contains("Packets:"));
        JsonNode screening = MAPPER.readTree(dir.resolve("out").resolve("r1").resolve("extension").resolve("extension-screening.json").toFile());
        assertEquals(0, screening.path("candidateRows").asInt());
        assertEquals(1, screening.path("tooFewKbRows").asInt(), "the reason is kept even when nothing qualified");
        assertEquals(9, screening.path("minKbRows").asInt());
    }

    @Test
    void theScreeningFileIsWrittenWhenThereAreCandidatesToo() throws Exception {
        assertEquals(0, run("extend", "--run-db", runDb.toString(), "--run-id", "r1", "--packets-only", "--out-dir", dir.resolve("out").toString()), err());
        JsonNode screening = MAPPER.readTree(dir.resolve("out").resolve("r1").resolve("extension").resolve("extension-screening.json").toFile());
        assertEquals(1, screening.path("qualifiedGroups").asInt());
        assertEquals(1, screening.path("candidateRows").asInt());
    }

    @Test
    void theModelDecidesTheCandidateAndTheJobPointsAtThePlacementJob() throws Exception {
        ChatClient client = (system, user, schemaName, schema) -> {
            assertEquals("ext_check", schemaName);
            String id = user.substring(user.indexOf("\"candId\":\"") + 10, user.indexOf("\"", user.indexOf("\"candId\":\"") + 10));
            String content = "{\"documentCode\":\"X-1\",\"decisions\":[{\"candId\":\"" + id + "\",\"verdict\":\"ASSIGN\",\"confidence\":\"HIGH\","
                    + "\"evidence\":[\"R5 looks like the examples\"],\"rationale\":\"same kind of row\"}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(new String[] {"extend", "--run-db", runDb.toString(), "--run-id", "r1", "--config", dir.resolve("none").toString()},
                ExtendCommand.VALUE_OPTIONS, ExtendCommand.FLAG_OPTIONS);
        assertEquals(0, ExtendCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());
        String jobId = store.latestJobId("r1", "EXTENSION");
        JsonNode job = store.job(jobId);
        assertEquals("fj-base", job.path("baseJobId").asText());
        assertEquals("ext-1", job.path("promptVersion").asText());
        assertEquals(1, job.path("documents").path(0).path("counts").path("ASSIGN_HIGH").asInt());
        assertTrue(out().contains("DONE"), out());
    }

    @Test
    void aPromptFileReplacesTheSystemPromptAndTheJobRecordsItsVersionAndHash() throws Exception {
        Path prompt = dir.resolve("ext.md");
        Files.writeString(prompt, "Maintained extension prompt.", StandardCharsets.UTF_8);
        String[] seen = new String[1];
        ChatClient client = (system, user, schemaName, schema) -> {
            seen[0] = system;
            assertEquals("ext_check", schemaName);
            String id = user.substring(user.indexOf("\"candId\":\"") + 10, user.indexOf("\"", user.indexOf("\"candId\":\"") + 10));
            String content = "{\"documentCode\":\"X-1\",\"decisions\":[{\"candId\":\"" + id + "\",\"verdict\":\"REJECT\",\"confidence\":\"LOW\","
                    + "\"evidence\":[],\"rationale\":\"no\"}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(new String[] {"extend", "--run-db", runDb.toString(), "--run-id", "r1", "--config", dir.resolve("none").toString(),
                "--prompt-file", prompt.toString(), "--prompt-version", "dyn-7"}, ExtendCommand.VALUE_OPTIONS, ExtendCommand.FLAG_OPTIONS);

        assertEquals(0, ExtendCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());

        assertEquals("Maintained extension prompt.", seen[0]);
        JsonNode job = store.job(store.latestJobId("r1", "EXTENSION"));
        assertEquals("dyn-7", job.path("promptVersion").asText());
        assertTrue(job.path("promptHash").asText().length() == 64, job.toString());
    }

    @Test
    void anUnknownJobOrAJobOfAnotherRunIsRefused() {
        assertEquals(1, run("extend", "--run-db", runDb.toString(), "--run-id", "r1", "--job", "nope", "--packets-only"));
        assertTrue(err().contains("Unknown job nope"), err());
        assertEquals(1, run("extend", "--run-db", runDb.toString(), "--run-id", "missing", "--packets-only"));
        assertTrue(err().contains("Unknown run missing"), err());
        assertEquals(1, run("extend", "--run-db", "nope.db", "--run-id", "r1"));
        assertTrue(err().contains("Run database not found"), err());
        assertEquals(1, run("extend", "--run-db", runDb.toString()));
        assertTrue(err().contains("Missing --run-id"), err());
    }
}
