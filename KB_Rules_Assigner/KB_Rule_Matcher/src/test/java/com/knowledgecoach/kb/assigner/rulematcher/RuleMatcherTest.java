package com.knowledgecoach.kb.assigner.rulematcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetDocumentLoader;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleMatcherTest {

    private static final String MANIFEST = "a".repeat(64);
    private static final String TARGET_JSON = """
            {"document": {"id": "AID-202"},
             "objects": [
               {"id": "t1", "type": "table", "order_index": 1},
               {"id": "r1", "type": "table_row", "parent_id": "t1", "order_index": 2},
               {"id": "c11", "type": "table_cell", "parent_id": "r1", "order_index": 3, "text": "Question"},
               {"id": "c12", "type": "table_cell", "parent_id": "r1", "order_index": 4, "text": ""},
               {"id": "r2", "type": "table_row", "parent_id": "t1", "order_index": 5},
               {"id": "c21", "type": "table_cell", "parent_id": "r2", "order_index": 6, "text": "Partner"},
               {"id": "c22", "type": "table_cell", "parent_id": "r2", "order_index": 7, "text": ""}
             ]}""";

    private Path kbFile;
    private Path targetFile;
    private RunDatabase runDatabase;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        targetFile = Files.writeString(dir.resolve("AID-202_enriched.json"), TARGET_JSON);
        kbFile = dir.resolve("kc_reference.db");
        runDatabase = RunDatabase.open(dir.resolve("runs.db"));
    }

    private void buildKb(boolean withShape) throws Exception {
        TargetTable table = TargetDocumentLoader.load(targetFile, "Compilations").tables().get(0);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kbFile); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + MANIFEST + "', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + MANIFEST + "')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, source_title TEXT, form_code TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 1, 'Compilations', 'AID-201')");
            s.executeUpdate("CREATE TABLE ref_family_route (route_pk INTEGER, build_id TEXT, family TEXT, route_type TEXT,"
                    + " source_title TEXT, form_prefix TEXT, form_code TEXT, priority INTEGER, evidence_json TEXT)");
            s.executeUpdate("CREATE TABLE ref_source_artifact (build_id TEXT, source_title TEXT, document_code TEXT, artifact_type TEXT, sha256 TEXT)");
            s.executeUpdate("CREATE TABLE ref_table_shape (build_id TEXT, shape_id TEXT, family TEXT, source_title TEXT,"
                    + " normalized_signature TEXT, structural_signature TEXT, header_signature TEXT, control_signature TEXT,"
                    + " hierarchy_signature TEXT, occurrence_count INTEGER)");
            s.executeUpdate("CREATE TABLE ref_table_shape_source (build_id TEXT, shape_id TEXT, document_id INTEGER,"
                    + " table_object_pk INTEGER, raw_source_json TEXT, occurrence_position INTEGER)");
            s.executeUpdate("CREATE TABLE ref_document_object (build_id TEXT, object_pk INTEGER, document_id INTEGER, canonical_id TEXT,"
                    + " object_type TEXT, source_layer TEXT, sequence_index INTEGER, table_ordinal INTEGER, row_ordinal INTEGER,"
                    + " cell_ordinal INTEGER, row_span INTEGER, column_span INTEGER, normalized_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, rule_instance_pk INTEGER, document_id INTEGER,"
                    + " source_rule_instance_id TEXT, rule_id TEXT, rule_name TEXT, category_id TEXT, provenance TEXT)");
            s.executeUpdate("CREATE TABLE ref_rule_parameter_group (build_id TEXT, group_pk INTEGER, rule_instance_pk INTEGER,"
                    + " group_position INTEGER, group_name TEXT, type_hint TEXT, can_repeat INTEGER, min_occurrences INTEGER)");
            s.executeUpdate("CREATE TABLE ref_rule_parameter (build_id TEXT, parameter_pk INTEGER, group_pk INTEGER, parameter_position INTEGER,"
                    + " repetition_index INTEGER, parameter_role TEXT, parameter_name TEXT, can_be_null INTEGER, resolution_status TEXT,"
                    + " raw_parameter_json TEXT, input_value_json TEXT, referenced_landlord_uri TEXT, referenced_original_object_id TEXT,"
                    + " referenced_object_pk INTEGER, referenced_document_id INTEGER, referenced_form_uri TEXT, accepts_input INTEGER,"
                    + " input_type TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (build_id TEXT, object_pk INTEGER, control_type TEXT, option_signature TEXT)");
            s.executeUpdate("CREATE TABLE ref_rule_scope_eligibility (build_id TEXT, rule_id TEXT, transfer_scope TEXT,"
                    + " placement_method TEXT, eligibility_class TEXT, confidence REAL, support_count INTEGER)");
            s.executeUpdate("CREATE TABLE ref_rule_transfer_bundle (build_id TEXT, rule_id TEXT, source_shape_id TEXT, support_count INTEGER,"
                    + " distinct_document_count INTEGER, conflict_count INTEGER, parameter_mapping_complete INTEGER)");
            String obj = "INSERT INTO ref_document_object VALUES ";
            s.executeUpdate(obj + "('b1', 1, 1, 'T1', 'table', 'CANONICAL', 1, 1, NULL, NULL, 1, 1, NULL)");
            s.executeUpdate(obj + "('b1', 2, 1, 'R1', 'table_row', 'CANONICAL', 2, 1, 1, NULL, 1, 1, NULL)");
            s.executeUpdate(obj + "('b1', 3, 1, 'C11', 'table_cell', 'CANONICAL', 3, 1, 1, 1, 1, 1, 'question')");
            s.executeUpdate(obj + "('b1', 4, 1, 'C12', 'table_cell', 'CANONICAL', 4, 1, 1, 2, 1, 1, '')");
            s.executeUpdate(obj + "('b1', 5, 1, 'R2', 'table_row', 'CANONICAL', 5, 1, 2, NULL, 1, 1, NULL)");
            s.executeUpdate(obj + "('b1', 6, 1, 'C21', 'table_cell', 'CANONICAL', 6, 1, 2, 1, 1, 1, 'partner')");
            s.executeUpdate(obj + "('b1', 7, 1, 'C22', 'table_cell', 'CANONICAL', 7, 1, 2, 2, 1, 1, '')");
            s.executeUpdate("INSERT INTO ref_rule_instance VALUES ('b1', 1, 1, 'RI-1', 'R-1', 'Rule one', 'cat', 'human')");
            s.executeUpdate("INSERT INTO ref_rule_parameter_group VALUES ('b1', 1, 1, 1, 'g', NULL, 0, 1)");
            s.executeUpdate("INSERT INTO ref_rule_parameter VALUES ('b1', 1, 1, 1, 0, 'Target', NULL, 0, 'RESOLVED_OBJECT', NULL,"
                    + " '{\"objectId\":\"C22\"}', NULL, NULL, 7, 1, NULL, 0, NULL)");
            if (withShape) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO ref_table_shape VALUES ('b1', 'S1', 'Compilations',"
                        + " 'Compilations', ?, ?, ?, ?, ?, 1)")) {
                    p.setString(1, table.normalizedSignature());
                    p.setString(2, table.structuralSignature());
                    p.setString(3, table.headerSignature());
                    p.setString(4, table.controlSignature());
                    p.setString(5, table.hierarchySignature());
                    p.executeUpdate();
                }
                s.executeUpdate("INSERT INTO ref_table_shape_source VALUES ('b1', 'S1', 1, 1, NULL, 1)");
            }
        }
    }

    private ParentDecision decision(ParentDecision.Mode mode, Long parent, String build, String manifest) {
        return new ParentDecision(ParentDecision.SCHEMA, "AID-202", mode, parent, parent == null ? null : "Compilations",
                parent == null ? null : "AID-201", "ANALYST_MAPPING_REQUIRED", 0.9, 0.8, "ann", "same workpaper", build,
                manifest, "2026-01-01T00:00:00Z", List.of());
    }

    private MatchSummary run(ParentDecision decision) throws Exception {
        KbDatabase kb = KbDatabase.open(kbFile);
        return new RuleMatcher().run(MatchRequest.withDefaults(kb, kb.requireBuild("b1"), runDatabase, targetFile, decision)
                .withRunId("t1"));
    }

    private String one(String sql) throws Exception {
        try (Connection c = runDatabase.connect(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    @Test
    void theParentsRuleIsPlacedOnTheAlignedTargetCellAndTheStableKeysAreStored() throws Exception {
        buildKb(true);
        byte[] before = Files.readAllBytes(kbFile);
        MatchSummary summary = run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b1", MANIFEST));

        assertTrue(summary.succeeded(), String.valueOf(summary.error()));
        assertEquals(1, summary.tables());
        assertEquals(1, summary.proposals());
        assertEquals(1, summary.parameterMappings());
        assertEquals(Map.of("HUMAN_REVIEW", 1L), summary.outcomes());   // no other KB document corroborates the shape
        assertEquals("AID-201", one("SELECT parent_form_code FROM run_document"));
        assertEquals("Compilations", one("SELECT parent_source_title FROM run_document"));
        assertEquals("MATCHED", one("SELECT decision FROM run_table_match"));
        assertEquals("AID-201", one("SELECT source_form_code FROM run_table_match"));
        assertEquals("T1", one("SELECT source_table_canonical_id FROM run_table_match"));
        assertEquals("RI-1", one("SELECT source_rule_instance_id FROM run_rule_proposal"));
        assertEquals("c22", one("SELECT target_object_id FROM run_rule_proposal"));
        assertEquals("C22", one("SELECT source_canonical_id FROM run_parameter_mapping"));
        assertEquals("MAPPED", one("SELECT status FROM run_parameter_mapping"));
        assertEquals(MANIFEST, one("SELECT kb_source_manifest_sha256 FROM run_kb_reference"));
        assertEquals("SUCCEEDED", one("SELECT status FROM run_inheritance"));
        assertTrue(runDatabase.verify().valid());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(kbFile)), "the KB file must not change");
    }

    @Test
    void aDecisionMadeOnAnotherBuildIsRefusedBeforeAnythingIsWritten() throws Exception {
        buildKb(true);
        assertThrows(IllegalArgumentException.class, () -> run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b0", MANIFEST)));
        assertEquals("0", one("SELECT COUNT(*) FROM run_inheritance"));
    }

    @Test
    void aBuildThatChangedSinceTheDecisionIsRefused() throws Exception {
        buildKb(true);
        assertThrows(IllegalArgumentException.class,
                () -> run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b1", "b".repeat(64))));
        assertEquals("0", one("SELECT COUNT(*) FROM run_inheritance"));
    }

    @Test
    void aDecisionWithoutAManifestHashIsRefused() throws Exception {
        buildKb(true);
        assertThrows(IllegalArgumentException.class, () -> run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b1", null)));
        assertEquals("0", one("SELECT COUNT(*) FROM run_inheritance"));
    }

    @Test
    void aParentThatIsNotInTheBuildIsRefused() throws Exception {
        buildKb(true);
        assertThrows(IllegalStateException.class, () -> run(decision(ParentDecision.Mode.CONFIRMED, 99L, "b1", MANIFEST)));
        assertEquals("0", one("SELECT COUNT(*) FROM run_inheritance"));
    }

    @Test
    void aDecisionForAnotherTargetIsRefused() throws Exception {
        buildKb(true);
        Files.writeString(targetFile, TARGET_JSON.replace("AID-202", "AID-303"));
        assertThrows(IllegalArgumentException.class, () -> run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b1", MANIFEST)));
    }

    @Test
    void noValidParentRecordsTheRunWithoutProposals() throws Exception {
        buildKb(true);
        MatchSummary summary = run(decision(ParentDecision.Mode.NO_VALID_PARENT, null, "b1", MANIFEST));
        assertTrue(summary.succeeded());
        assertEquals(0, summary.proposals());
        assertEquals("NO_VALID_PARENT", one("SELECT status FROM run_document"));
        assertEquals("1", one("SELECT json_extract(configuration_json, '$.explicitNoParent') FROM run_inheritance"));
    }

    @Test
    void aParentWithoutTablesFailsTheDocumentButKeepsTheRunRecord() throws Exception {
        buildKb(false);
        MatchSummary summary = run(decision(ParentDecision.Mode.CONFIRMED, 1L, "b1", MANIFEST));
        assertEquals("COMPLETED_WITH_ERRORS", summary.status());
        assertEquals("FAILED", one("SELECT status FROM run_document"));
        assertEquals("0", one("SELECT COUNT(*) FROM run_rule_proposal"));
        assertTrue(one("SELECT error_message FROM run_inheritance").contains("no table occurrences"));
        assertTrue(runDatabase.verify().valid());
    }
}
