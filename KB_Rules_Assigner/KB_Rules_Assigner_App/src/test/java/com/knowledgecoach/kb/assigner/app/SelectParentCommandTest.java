package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.handoff.HandoffJson;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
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

class SelectParentCommandTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path kb;
    private Path target;
    private Path config;
    private Path outDir;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        kb = dir.resolve("kc_reference.db");
        String hash = "a".repeat(64);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + hash + "', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + hash + "')");
            s.executeUpdate("CREATE TABLE ref_document (document_id INTEGER, build_id TEXT, source_title TEXT, form_code TEXT, family TEXT,"
                    + " object_count INTEGER, control_count INTEGER, rule_count INTEGER)");
            s.executeUpdate("INSERT INTO ref_document VALUES (1, 'b1', 'Compilations', 'CMP-101', 'CMP', 10, 0, 4)");
            s.executeUpdate("INSERT INTO ref_document VALUES (2, 'b1', 'Audit', 'AUD-100', 'AUD', 5, 0, 1)");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, document_id INTEGER, rule_id TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER)");
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, canonical_id TEXT,"
                    + " parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, table_ordinal INTEGER, row_ordinal INTEGER,"
                    + " cell_ordinal INTEGER, original_cms_id TEXT, normalized_text TEXT)");
            String insert = "INSERT INTO ref_document_object VALUES ";
            s.executeUpdate(insert + "(1, 'b1', 1, 'T1', NULL, 'table', 'CANONICAL', 1, NULL, NULL, NULL, NULL)");
            s.executeUpdate(insert + "(2, 'b1', 1, 'R1', 1, 'table_row', 'CANONICAL', 1, 1, NULL, NULL, NULL)");
            s.executeUpdate(insert + "(3, 'b1', 1, 'C1', 2, 'table_cell', 'CANONICAL', 1, 1, 1, NULL, NULL)");
            s.executeUpdate(insert + "(4, 'b1', 1, 'P1', 3, 'paragraph', 'CANONICAL', 1, NULL, NULL, NULL, 'review procedure')");
        }
        target = Files.writeString(dir.resolve("CMP-101_enriched.json"), """
                {"document": {"id": "CMP-101"},
                 "objects": [
                   {"id": "t1", "type": "table", "order_index": 1},
                   {"id": "r1", "type": "table_row", "parent_id": "t1", "order_index": 2},
                   {"id": "c1", "type": "table_cell", "parent_id": "r1", "order_index": 3, "text": "Review procedure"}
                 ]}""");
        config = Files.writeString(dir.resolve("parent_ranking.json"), "{\"preferredTitle\": \"Compilations\", \"overrides\": []}");
        outDir = dir.resolve("decisions");
    }

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private int select(String... extra) {
        String[] base = {"select-parent", "--kb-db", kb.toString(), "--target", target.toString(), "--config", config.toString(),
                "--out-dir", outDir.toString()};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return run(all);
    }

    private ParentDecision written() throws Exception {
        return HandoffJson.read(outDir.resolve("CMP-101.parent-decision.json"), ParentDecision.class);
    }

    private Path targetsFile(Path... outDirs) throws Exception {
        StringBuilder json = new StringBuilder("[");
        for (Path dir : outDirs) {
            json.append(json.length() > 1 ? "," : "").append("{\"target\":").append(quoted(target)).append(",\"outDir\":").append(quoted(dir)).append("}");
        }
        json.append(",{\"target\":").append(quoted(target.resolveSibling("missing_enriched.json"))).append(",\"outDir\":").append(quoted(outDir)).append("}]");
        return Files.writeString(target.resolveSibling("targets.json"), json);
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }

    @Test
    void manyTargetsAreRankedWithOneKbLoadAndABadOneDoesNotStopTheRest() throws Exception {
        Path first = outDir.resolve("a");
        Path second = outDir.resolve("b");
        Path targets = targetsFile(first, second);

        assertEquals(0, run("select-parents", "--kb-db", kb.toString(), "--targets", targets.toString(), "--config", config.toString()), err());

        assertTrue(out().contains("loaded once"), out());
        assertTrue(out().contains("RESULT\tOK\t0\tCMP-101\tRECOMMENDED\tCMP-101"), out());
        assertTrue(out().contains("RESULT\tOK\t1\tCMP-101\tRECOMMENDED\tCMP-101"), out());
        assertTrue(out().contains("RESULT\tFAILED\t2\t"), out());
        assertTrue(out().contains("Ranked 2 of 3"), out());
        for (Path dir : new Path[] {first, second}) {
            ParentDecision d = HandoffJson.read(dir.resolve("CMP-101.parent-decision.json"), ParentDecision.class);
            assertEquals(ParentDecision.Mode.RECOMMENDED, d.mode());
            assertEquals("CMP-101", d.parentFormCode());
        }
    }

    @Test
    void theBatchCanConfirmTheTopParentAndNeedsAnAnalystForThat() throws Exception {
        Path targets = targetsFile(outDir.resolve("a"));

        assertEquals(1, run("select-parents", "--kb-db", kb.toString(), "--targets", targets.toString(), "--config", config.toString(), "--confirm-top"));
        assertTrue(err().contains("--analyst and --rationale"), err());

        assertEquals(0, run("select-parents", "--kb-db", kb.toString(), "--targets", targets.toString(), "--config", config.toString(),
                "--confirm-top", "--analyst", "ann", "--rationale", "trusted the ranking"), err());
        ParentDecision d = HandoffJson.read(outDir.resolve("a").resolve("CMP-101.parent-decision.json"), ParentDecision.class);
        assertEquals(ParentDecision.Mode.CONFIRMED, d.mode());
        assertEquals("ann", d.analyst());
        assertTrue(out().contains("RESULT\tOK\t0\tCMP-101\tCONFIRMED\tCMP-101"), out());
    }

    @Test
    void aBatchWithoutTargetsOrConfigIsRefused() throws Exception {
        Path empty = Files.writeString(target.resolveSibling("empty.json"), "[]");

        assertEquals(1, run("select-parents", "--kb-db", kb.toString(), "--targets", empty.toString(), "--config", config.toString()));
        assertTrue(err().contains("JSON array"), err());
        assertEquals(1, run("select-parents", "--kb-db", kb.toString(), "--targets", empty.toString(), "--config", "nope.json"));
        assertTrue(err().contains("Ranking config not found"), err());
    }

    @Test
    void withoutAnAnalystTheDecisionIsOnlyRecommended() throws Exception {
        assertEquals(0, select(), err());
        ParentDecision d = written();
        assertEquals(ParentDecision.Mode.RECOMMENDED, d.mode());
        assertEquals("CMP-101", d.parentFormCode());
        assertEquals("b1", d.kbBuildId());
        assertTrue(out().contains("Decision: RECOMMENDED parent CMP-101"), out());
        assertTrue(out().contains("(shadow runs only)"), out());
    }

    @Test
    void anAnalystCanConfirmAnotherParentByFormCode() throws Exception {
        assertEquals(0, select("--confirm", "AUD-100", "--analyst", "ann", "--rationale", "same workpaper, renamed"), err());
        ParentDecision d = written();
        assertEquals(ParentDecision.Mode.CONFIRMED, d.mode());
        assertEquals("AUD-100", d.parentFormCode());
        assertEquals("ann", d.analyst());
    }

    @Test
    void confirmTopConfirmsTheRankedFirstParentInOneRun() throws Exception {
        assertEquals(0, select("--confirm-top", "--analyst", "ann", "--rationale", "trusted the ranking"), err());
        ParentDecision d = written();
        assertEquals(ParentDecision.Mode.CONFIRMED, d.mode());
        assertEquals("CMP-101", d.parentFormCode(), "the same parent a plain run recommends");
        assertEquals("ann", d.analyst());
        assertEquals("trusted the ranking", d.rationale());
    }

    @Test
    void confirmTopNeedsAnAnalystAndExcludesTheOtherDecisions() {
        assertEquals(1, select("--confirm-top"));
        assertTrue(err().contains("--analyst and --rationale"), err());
        assertEquals(1, select("--confirm-top", "--confirm", "1", "--analyst", "ann", "--rationale", "x"));
        assertTrue(err().contains("exclude each other"), err());
        assertEquals(1, select("--confirm-top", "--no-valid-parent", "--analyst", "ann", "--rationale", "x"));
        assertFalse(Files.exists(outDir));
    }

    @Test
    void anAnalystCanDeclareThatNoValidParentExists() throws Exception {
        assertEquals(0, select("--no-valid-parent", "--analyst", "ann", "--rationale", "new form"), err());
        ParentDecision d = written();
        assertEquals(ParentDecision.Mode.NO_VALID_PARENT, d.mode());
        assertEquals(null, d.parentDocumentId());
        assertFalse(d.candidates().isEmpty());
    }

    @Test
    void invalidCombinationsAreRejectedBeforeAnythingIsRead() {
        assertEquals(1, select("--confirm", "1", "--no-valid-parent", "--analyst", "ann", "--rationale", "x"));
        assertTrue(err().contains("exclude each other"), err());
        assertEquals(1, select("--confirm", "1"));
        assertTrue(err().contains("--analyst and --rationale"), err());
        assertEquals(1, select("--top", "0"));
        assertFalse(Files.exists(outDir));
    }

    @Test
    void anUnknownParentIsRefusedAndNoFileIsWritten() {
        assertEquals(1, select("--confirm", "ZZZ-9", "--analyst", "ann", "--rationale", "x"));
        assertTrue(err().contains("No KB document with form code ZZZ-9"), err());
        assertFalse(Files.exists(outDir));
    }

    @Test
    void aMissingConfigIsReported() {
        assertEquals(1, run("select-parent", "--kb-db", kb.toString(), "--target", target.toString(), "--config", "nope.json"));
        assertTrue(err().contains("Ranking config not found"), err());
    }
}
