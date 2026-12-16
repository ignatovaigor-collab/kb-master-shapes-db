package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MatchRulesCommandTest {

    private static final String MANIFEST = "a".repeat(64);
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path kb;
    private Path target;
    private Path decision;
    private Path runDb;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        kb = dir.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kb); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + MANIFEST + "', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + MANIFEST + "')");
        }
        target = Files.writeString(dir.resolve("AID-202_enriched.json"), "{\"document\": {\"id\": \"AID-202\"}}");
        decision = dir.resolve("AID-202.parent-decision.json");
        HandoffJson.write(decision, new ParentDecision(ParentDecision.SCHEMA, "AID-202", ParentDecision.Mode.NO_VALID_PARENT,
                null, null, null, null, null, null, "ann", "new form", "b1", MANIFEST, "2026-01-01T00:00:00Z", List.of()));
        runDb = dir.resolve("runs.db");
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

    @Test
    void aNoValidParentDecisionRecordsASucceededRunWithoutProposals() throws Exception {
        assertEquals(0, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                decision.toString(), "--run-db", runDb.toString(), "--run-id", "r1"), err());
        assertTrue(out().contains("Run r1 on KB build b1 (shadow runs only): SUCCEEDED"), out());
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + runDb); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT status FROM run_document")) {
            assertTrue(r.next());
            assertEquals("NO_VALID_PARENT", r.getString(1));
        }
    }

    @Test
    void missingFilesAndOptionsAreReported() {
        assertEquals(1, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString()));
        assertTrue(err().contains("Missing --parent-decision"), err());
        assertEquals(1, run("match-rules", "--kb-db", kb.toString(), "--target", "nope.json", "--parent-decision",
                decision.toString()));
        assertTrue(err().contains("Target file not found"), err());
        assertEquals(1, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                "nope.json"));
        assertTrue(err().contains("Parent decision not found"), err());
        assertEquals(1, run("match-rules", "--oops", "x"));
    }

    @Test
    void aDecisionForAnotherBuildIsRefusedBeforeTheRunDatabaseIsCreated() throws Exception {
        HandoffJson.write(decision, new ParentDecision(ParentDecision.SCHEMA, "AID-202", ParentDecision.Mode.NO_VALID_PARENT,
                null, null, null, null, null, null, "ann", "new form", "b0", MANIFEST, "2026-01-01T00:00:00Z", List.of()));
        assertEquals(1, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                decision.toString(), "--run-db", runDb.toString()));
        assertTrue(err().contains("select the parent again"), err());
        assertTrue(!Files.exists(runDb));
    }

    @Test
    void theSiblingsFileIsReadAndAMissingOrUnknownOneIsRefused(@TempDir Path other) throws Exception {
        Path siblings = other.resolve("siblings.json");
        HandoffJson.write(siblings, new com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex(List.of(
                new com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex.Sibling("CMP-100", 95, target.toString(), null, null))));

        assertEquals(0, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                decision.toString(), "--run-db", runDb.toString(), "--run-id", "r1", "--siblings", siblings.toString(),
                "--foreign-min-score", "0.9"), err());

        assertEquals(1, run("match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                decision.toString(), "--run-db", runDb.toString(), "--run-id", "r2", "--siblings", other.resolve("none.json").toString()));
        assertTrue(err().contains("Siblings file not found"), err());
    }

    @Test
    void aRunIdThatAlreadyExistsIsRefused() {
        String[] args = {"match-rules", "--kb-db", kb.toString(), "--target", target.toString(), "--parent-decision",
                decision.toString(), "--run-db", runDb.toString(), "--run-id", "r1"};
        assertEquals(0, run(args));
        assertEquals(1, run(args));
    }
}
