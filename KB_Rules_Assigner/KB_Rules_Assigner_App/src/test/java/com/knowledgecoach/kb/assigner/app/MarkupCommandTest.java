package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ChatClient;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MarkupCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MANIFEST = "a".repeat(64);
    private static final String TARGET = """
            {"document": {"id": "X-1"},
             "html_objects": [
               {"id": "t1", "tag": "TABLE", "document_order": 1},
               {"id": "r1", "tag": "TR", "parent_id": "t1", "document_order": 2, "attributes": {"data-row-type": "header"}},
               {"id": "c11", "tag": "TD", "parent_id": "r1", "document_order": 3},
               {"id": "x11", "tag": "SPAN", "parent_id": "c11", "document_order": 4, "node_value": "Task"},
               {"id": "c12", "tag": "TD", "parent_id": "r1", "document_order": 5},
               {"id": "x12", "tag": "SPAN", "parent_id": "c12", "document_order": 6, "node_value": "Sign"},
               {"id": "r2", "tag": "TR", "parent_id": "t1", "document_order": 7},
               {"id": "c21", "tag": "TD", "parent_id": "r2", "document_order": 8},
               {"id": "x21", "tag": "SPAN", "parent_id": "c21", "document_order": 9, "node_value": "Do it"},
               {"id": "c22", "tag": "TD", "parent_id": "r2", "document_order": 10},
               {"id": "c23", "tag": "TD", "parent_id": "r2", "document_order": 11}
             ]}""";
    private static final String PASS1_PACKET = "{\"items\":[{\"itemId\":\"X-1-001\",\"locationParameters\":[{\"key\":\"g0.p0.r0\",\"role\":\"Target\","
            + "\"kbAt\":{\"T\":1,\"R\":2,\"C\":2},\"kbControl\":{\"type\":\"text\"}}]}]}";

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path dir;
    private Path file;
    private JudgementStore store;
    private Path runDb;
    private Path kb;
    private Path target;

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        file = Files.writeString(temp.resolve("x.json"), "{}");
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

    /** Run r1 of X-1 (parent 5, build b1) with one applied placement at T1 R2 C1, its pass 1 packet, a small KB and the target. */
    private void fullFixture() throws Exception {
        runDb = ConsolidationFixture.runDb(dir);
        RunDatabase database = RunDatabase.open(runDb);
        store = new JudgementStore(database, MAPPER);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_kb_reference VALUES ('r1','b1','kb.db',11,'VALIDATING','" + MANIFEST + "','2026-01-01')");
        }
        store.saveChunk(new JudgementStore.ChunkRecord("fj-1", "X-1", 1, "X-1_kz_chunk01", "hash", 1, "DONE", 1, "stop", 1, 1, 0, 1, 200,
                null, null, PASS1_PACKET, "{}"), null);
        kb = dir.resolve("kb.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + MANIFEST + "')");
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, original_cms_id TEXT,"
                    + " canonical_id TEXT, parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, sequence_index INTEGER,"
                    + " table_ordinal INTEGER, row_ordinal INTEGER, cell_ordinal INTEGER, displayed_text TEXT, normalized_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_object_attribute (build_id TEXT, object_pk INTEGER, attribute_name TEXT, attribute_value TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER, control_type TEXT, raw_control_json TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_option (build_id TEXT, control_pk INTEGER, option_position INTEGER, option_text TEXT, option_value TEXT)");
            String[][] cells = {{"1", "1", "Task", null}, {"1", "2", "Sign", null}, {"2", "1", "Do it", null}, {"2", "2", null, "sig"},
                    {"2", "3", null, "sel"}};
            int pk = 1;
            for (String[] cell : cells) {
                s.executeUpdate("INSERT INTO ref_document_object VALUES (" + pk + ", 'b1', 5, " + (cell[3] == null ? "NULL" : "'" + cell[3] + "'")
                        + ", 'C" + pk + "', NULL, 'table_cell', 'CANONICAL', " + pk + ", 1, " + cell[0] + ", " + cell[1] + ", NULL, NULL)");
                pk++;
                if (cell[2] != null) {
                    s.executeUpdate("INSERT INTO ref_document_object VALUES (" + pk + ", 'b1', 5, NULL, 'P" + pk + "', NULL, 'paragraph', 'CANONICAL', "
                            + pk + ", 1, " + cell[0] + ", " + cell[1] + ", '" + cell[2] + "', '" + cell[2] + "')");
                    pk++;
                }
            }
            s.executeUpdate("INSERT INTO ref_document_object VALUES (90, 'b1', 5, 'sig', 'H90', NULL, 'html:td', 'HTML', 90, NULL, NULL, NULL, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (1, 'b1', 90, 'signoff', '{\"attributes\":{}}')");
            s.executeUpdate("INSERT INTO ref_document_object VALUES (91, 'b1', 5, 'sel', 'H91', NULL, 'html:td', 'HTML', 91, NULL, NULL, NULL, NULL, NULL)");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (2, 'b1', 91, 'singleSelect', '{\"attributes\":{\"class\":\"wk-field-select\"}}')");
            s.executeUpdate("INSERT INTO ref_input_option VALUES ('b1', 2, 1, 'Yes', 'yes')");
        }
        target = Files.writeString(dir.resolve("X-1_enriched.json"), TARGET);
    }

    private String[] args(String... extra) {
        String[] base = {"markup", "--kb-db", kb.toString(), "--build", "b1", "--run-db", runDb.toString(), "--run-id", "r1",
                "--target", target.toString(), "--out-dir", dir.resolve("out").toString(), "--config", dir.resolve("none").toString()};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return all;
    }

    @Test
    void missingFilesAreReportedBeforeAnythingIsOpened() {
        assertEquals(1, run("markup", "--kb-db", "nope.db", "--run-db", file.toString(), "--run-id", "r1", "--target", file.toString()));
        assertTrue(err().contains("KB database not found"), err());
        assertEquals(1, run("markup", "--kb-db", file.toString(), "--run-db", file.toString(), "--run-id", "r1", "--target", "nope.json"));
        assertTrue(err().contains("Target file not found"), err());
        assertEquals(1, run("markup", "--kb-db", file.toString(), "--run-db", "nope.db", "--run-id", "r1", "--target", file.toString()));
        assertTrue(err().contains("Run database not found"), err());
    }

    @Test
    void theRunTheKbAndTheTargetAreRequiredAndUnknownOptionsAreRejected() {
        assertEquals(1, run("markup", "--run-db", file.toString(), "--target", file.toString(), "--kb-db", file.toString()));
        assertTrue(err().contains("Missing"), err());
        assertEquals(1, run("markup", "--oops", "x"));
        assertTrue(err().contains("Unknown option --oops"), err());
    }

    @Test
    void theCommandIsListedInTheUsage() {
        assertEquals(0, run("help"));
        assertTrue(out().contains("markup         --run-db"));
    }

    @Test
    void packetsOnlyWritesTheWindowWithTheKbKindAndMakesNoJob() throws Exception {
        fullFixture();

        assertEquals(0, run(args("--packets-only")), err());

        assertTrue(out().contains("Tables with applied placements: [1]; without (not sent): []"), out());
        JsonNode packet = MAPPER.readTree(dir.resolve("out").resolve("r1").resolve("markup").resolve("X-1-T01-W1_mk.json").toFile());
        assertEquals("X-1-T01-W1", packet.path("document").path("windowId").asText());
        assertEquals(2, packet.path("document").path("rowsInTable").asInt());
        JsonNode parameter = packet.path("placedRules").get(0).path("parameters").get(0);
        assertEquals("{\"role\":\"Target\",\"R\":2,\"C\":1,\"kb\":{\"T\":1,\"R\":2,\"C\":2},\"kbKind\":\"SIGNOFF\"}", parameter.toString());
        assertEquals("SIGNOFF", packet.path("kbTables").get(0).path("rows").get(1).path("cells").get(1).path("control").path("kind").asText());
        assertNull(store.latestJobId("r1", "MARKUP"));
    }

    @Test
    void theModelDecidesTheWindowAndTheJobPointsAtThePlacementJobWithoutChangingIt() throws Exception {
        fullFixture();
        ChatClient client = (system, user, schemaName, schema) -> {
            assertEquals("markup_check", schemaName);
            String content = "{\"tables\":[{\"T\":1,\"controls\":[{\"R\":2,\"C\":2,\"kind\":\"SIGNOFF\",\"cloneFrom\":null,\"confidence\":\"HIGH\","
                    + "\"evidence\":[\"KB column 2\"]}],\"hierarchy\":[]}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(args(), MarkupCommand.VALUE_OPTIONS, MarkupCommand.FLAG_OPTIONS);

        assertEquals(0, MarkupCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());

        String jobId = store.latestJobId("r1", "MARKUP");
        JsonNode job = store.job(jobId);
        assertEquals("MARKUP", job.path("passKind").asText());
        assertEquals("fj-1", job.path("baseJobId").asText());
        assertEquals("mk-2", job.path("promptVersion").asText());
        assertEquals(1, job.path("documents").path(0).path("counts").path("CONTROL").asInt());
        assertEquals("X-1-T01-W1.c2.2", store.decisions(jobId, "X-1").get(0).path("itemId").asText());
        assertEquals(1, store.decisions("fj-1", "X-1").size());
        assertNull(store.latestJobId("r1", "EXTENSION"));
        assertTrue(out().contains("DONE"), out());
        assertTrue(out().contains("controls applied 1, for review 0; child rows applied 0, for review 0"), out());
        assertTrue(out().contains("\"controlsConfidence\":\"HIGH\""), out());
    }

    @Test
    void aDropDownTheModelCopiesFromTheKbIsStoredInTheRunDatabaseAfterTheJob() throws Exception {
        fullFixture();
        ChatClient client = (system, user, schemaName, schema) -> {
            String content = "{\"tables\":[{\"T\":1,\"controls\":[{\"R\":2,\"C\":3,\"kind\":\"SELECT\",\"cloneFrom\":{\"kbT\":1,\"kbR\":2,\"kbC\":3},"
                    + "\"confidence\":\"HIGH\",\"evidence\":[\"KB column 3\"]}],\"hierarchy\":[]}]}";
            return new ChatClient.Completion(200, content, "stop", 10, 5, 0, 2, null, "{}", null);
        };
        Options options = Options.parse(args(), MarkupCommand.VALUE_OPTIONS, MarkupCommand.FLAG_OPTIONS);

        assertEquals(0, MarkupCommand.run(options, new PrintStream(outBytes, true, StandardCharsets.UTF_8), client), out());

        try (Connection c = RunDatabase.open(runDb).connect(); Statement s = c.createStatement();
             var r = s.executeQuery("SELECT kb_table, kb_row, kb_cell, control_html FROM run_source_control WHERE inheritance_run_id = 'r1'")) {
            assertTrue(r.next(), "the drop-down is stored");
            assertEquals("1/2/3", r.getInt(1) + "/" + r.getInt(2) + "/" + r.getInt(3));
            assertTrue(r.getString(4).startsWith("<select"), r.getString(4));
            assertTrue(!r.next());
        }
    }
}
