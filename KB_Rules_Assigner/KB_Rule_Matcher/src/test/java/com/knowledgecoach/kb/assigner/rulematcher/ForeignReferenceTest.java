package com.knowledgecoach.kb.assigner.rulematcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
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
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A rule of KB document 1 refers to a cell of KB document 2 (CMP-100); AID-202 is matched, CMP-100 is its new edition. */
class ForeignReferenceTest {

    private static final String MANIFEST = "a".repeat(64);
    private static final String OTHER_LANDLORD = "http://x/taakc/other-form";
    private static final String TABLE_JSON = """
            {"document": {"id": "%s"},
             "objects": [
               {"id": "%st1", "type": "table", "order_index": 1},
               {"id": "%sr1", "type": "table_row", "parent_id": "%st1", "order_index": 2},
               {"id": "%sc11", "type": "table_cell", "parent_id": "%sr1", "order_index": 3, "text": "Question"},
               {"id": "%sc12", "type": "table_cell", "parent_id": "%sr1", "order_index": 4, "text": ""},
               {"id": "%sr2", "type": "table_row", "parent_id": "%st1", "order_index": 5},
               {"id": "%sc21", "type": "table_cell", "parent_id": "%sr2", "order_index": 6, "text": "Partner"},
               {"id": "%sc22", "type": "table_cell", "parent_id": "%sr2", "order_index": 7, "text": ""}
             ]}""";

    private Path dir;
    private Path kbFile;
    private Path targetFile;
    private Path siblingFile;
    private RunDatabase runDatabase;

    private static String table(String code, String prefix) {
        return TABLE_JSON.replace("%s", "\u0000").replaceFirst("\u0000", code).replace("\u0000", prefix);
    }

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        targetFile = Files.writeString(dir.resolve("AID-202_enriched.json"), table("AID-202", ""));
        siblingFile = Files.writeString(dir.resolve("CMP-100_enriched.json"), table("CMP-100", "s-"));
        kbFile = dir.resolve("kc_reference.db");
        runDatabase = RunDatabase.open(dir.resolve("runs.db"));
        buildKb();
    }

    private void buildKb() throws Exception {
        TargetTable shape = TargetDocumentLoader.load(targetFile, "Compilations").tables().get(0);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + kbFile); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + MANIFEST + "', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + MANIFEST + "')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, source_title TEXT, form_code TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 1, 'Compilations', 'AID-201')");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 2, 'Compilations', 'CMP-100')");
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
            for (int document = 1; document <= 2; document++) {
                int base = (document - 1) * 7;
                String d = String.valueOf(document);
                s.executeUpdate(obj + "('b1', " + (base + 1) + ", " + d + ", 'T1', 'table', 'CANONICAL', 1, 1, NULL, NULL, 1, 1, NULL)");
                s.executeUpdate(obj + "('b1', " + (base + 2) + ", " + d + ", 'R1', 'table_row', 'CANONICAL', 2, 1, 1, NULL, 1, 1, NULL)");
                s.executeUpdate(obj + "('b1', " + (base + 3) + ", " + d + ", 'C11', 'table_cell', 'CANONICAL', 3, 1, 1, 1, 1, 1, 'question')");
                s.executeUpdate(obj + "('b1', " + (base + 4) + ", " + d + ", 'C12', 'table_cell', 'CANONICAL', 4, 1, 1, 2, 1, 1, '')");
                s.executeUpdate(obj + "('b1', " + (base + 5) + ", " + d + ", 'R2', 'table_row', 'CANONICAL', 5, 1, 2, NULL, 1, 1, NULL)");
                s.executeUpdate(obj + "('b1', " + (base + 6) + ", " + d + ", 'C21', 'table_cell', 'CANONICAL', 6, 1, 2, 1, 1, 1, 'partner')");
                s.executeUpdate(obj + "('b1', " + (base + 7) + ", " + d + ", 'C22', 'table_cell', 'CANONICAL', 7, 1, 2, 2, 1, 1, '')");
            }
            s.executeUpdate("INSERT INTO ref_rule_instance VALUES ('b1', 1, 1, 'RI-1', 'R-1', 'Rule one', 'cat', 'human')");
            s.executeUpdate("INSERT INTO ref_rule_parameter_group VALUES ('b1', 1, 1, 1, 'g', NULL, 0, 1)");
            s.executeUpdate("INSERT INTO ref_rule_parameter VALUES ('b1', 1, 1, 1, 0, 'Target', NULL, 0, 'RESOLVED_OBJECT', NULL,"
                    + " '{\"objectId\":\"C22\"}', NULL, NULL, 7, 1, NULL, 0, NULL)");
            s.executeUpdate("INSERT INTO ref_rule_parameter VALUES ('b1', 2, 1, 2, 0, 'Answer', NULL, 0, 'RESOLVED_OBJECT', NULL,"
                    + " '{\"objectId\":\"OLD-C22\",\"landlord\":\"" + OTHER_LANDLORD + "\"}', '" + OTHER_LANDLORD + "', 'OLD-C22', 14, 2, NULL, 0, NULL)");
            for (String shapeId : new String[] {"S1", "S2"}) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO ref_table_shape VALUES ('b1', ?, 'Compilations',"
                        + " 'Compilations', ?, ?, ?, ?, ?, 1)")) {
                    p.setString(1, shapeId);
                    p.setString(2, shape.normalizedSignature());
                    p.setString(3, shape.structuralSignature());
                    p.setString(4, shape.headerSignature());
                    p.setString(5, shape.controlSignature());
                    p.setString(6, shape.hierarchySignature());
                    p.executeUpdate();
                }
            }
            s.executeUpdate("INSERT INTO ref_table_shape_source VALUES ('b1', 'S1', 1, 1, NULL, 1)");
            s.executeUpdate("INSERT INTO ref_table_shape_source VALUES ('b1', 'S2', 2, 8, NULL, 1)");
        }
    }

    private ParentDecision decision() {
        return new ParentDecision(ParentDecision.SCHEMA, "AID-202", ParentDecision.Mode.CONFIRMED, 1L, "Compilations", "AID-201",
                "ANALYST_MAPPING_REQUIRED", 0.9, 0.8, "ann", "same workpaper", "b1", MANIFEST, "2026-01-01T00:00:00Z", List.of());
    }

    private MatchSummary run(SiblingIndex siblings) throws Exception {
        KbDatabase kb = KbDatabase.open(kbFile);
        MatchRequest request = MatchRequest.withDefaults(kb, kb.requireBuild("b1"), runDatabase, targetFile, decision()).withRunId("t1");
        return new RuleMatcher().run(siblings == null ? request : request.withSiblings(siblings, 0.85));
    }

    private String[] row() throws Exception {
        try (Connection c = runDatabase.connect(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT status, kb_form_code, roles, sibling_code, sibling_object_id, sibling_table, sibling_row,"
                     + " sibling_cell, score, kb_object_id, kb_landlord_uri, kb_table, kb_row, kb_cell, object_type FROM run_foreign_reference")) {
            if (!r.next()) return null;
            String[] out = new String[15];
            for (int i = 0; i < out.length; i++) out[i] = r.getString(i + 1);
            assertTrue(!r.next(), "one row per referenced object");
            return out;
        }
    }

    private SiblingIndex index(SiblingIndex.Sibling... siblings) {
        return new SiblingIndex(List.of(siblings));
    }

    private SiblingIndex.Sibling cmp100(long parent) {
        return new SiblingIndex.Sibling("CMP-100", parent, siblingFile.toString(), null, null);
    }

    @Test
    void aReferenceIntoAnotherFormIsFoundInTheTitlesNewEditionOfThatForm() throws Exception {
        MatchSummary summary = run(index(cmp100(2)));

        assertTrue(summary.succeeded(), String.valueOf(summary.error()));
        String[] r = row();
        assertEquals("RESOLVED", r[0]);
        assertEquals("CMP-100", r[1]);
        assertEquals("Answer", r[2]);
        assertEquals("CMP-100", r[3]);
        assertEquals("s-c22", r[4]);
        assertEquals("1/2/2", r[5] + "/" + r[6] + "/" + r[7], "table, row and cell of the new edition");
        assertTrue(Double.parseDouble(r[8]) >= 0.85, r[8]);
        assertEquals("OLD-C22", r[9]);
        assertEquals("http://x/taakc/other-form", r[10]);
        assertEquals("1/2/2", r[11] + "/" + r[12] + "/" + r[13], "where the object sits in the KB form");
        assertEquals("table_cell", r[14]);
        assertTrue(runDatabase.verify().valid());
    }

    @Test
    void withoutASiblingIndexOrWithoutADocumentWhoseParentIsThatFormTheReferenceHasNoSibling() throws Exception {
        run(null);
        assertEquals("NO_SIBLING", row()[0]);
    }

    @Test
    void aTitleDocumentWhoseParentIsAnotherFormIsNoSibling() throws Exception {
        run(index(cmp100(1)));
        assertEquals("NO_SIBLING", row()[0]);
    }

    @Test
    void twoDocumentsWithTheSameParentMakeTheReferenceAmbiguous() throws Exception {
        MatchSummary summary = run(index(cmp100(2), new SiblingIndex.Sibling("CMP-100A", 2, siblingFile.toString(), null, null)));

        assertTrue(summary.succeeded());
        String[] r = row();
        assertEquals("AMBIGUOUS", r[0]);
        assertNull(r[4]);
    }

    @Test
    void theDocumentBeingMatchedIsNeverItsOwnSibling() throws Exception {
        run(index(new SiblingIndex.Sibling("AID-202", 2, targetFile.toString(), null, null)));
        assertEquals("NO_SIBLING", row()[0]);
    }

    @Test
    void aSiblingWhoseTableDoesNotMatchTheKbFormIsNotAligned() throws Exception {
        Files.writeString(siblingFile, "{\"document\": {\"id\": \"CMP-100\"}, \"objects\": [{\"id\": \"t9\", \"type\": \"table\", \"order_index\": 1},"
                + " {\"id\": \"r9\", \"type\": \"table_row\", \"parent_id\": \"t9\", \"order_index\": 2},"
                + " {\"id\": \"c91\", \"type\": \"table_cell\", \"parent_id\": \"r9\", \"order_index\": 3, \"text\": \"Totally different\"}]}");

        run(index(cmp100(2)));

        String[] r = row();
        assertEquals("NOT_ALIGNED", r[0]);
        assertEquals("CMP-100", r[3]);
    }

    @Test
    void aSiblingWhoseTargetFileIsMissingIsNotAligned() throws Exception {
        run(index(new SiblingIndex.Sibling("CMP-100", 2, dir.resolve("gone.json").toString(), null, null)));

        assertEquals("NOT_ALIGNED", row()[0]);
    }

    @Test
    void aMatchOfTheSiblingBelowTheCellBarIsLowScoreAndAnUnknownKbFormIsNotInTheKb() throws Exception {
        KbDatabase kb = KbDatabase.open(kbFile);
        try (Connection c = kb.connect()) {
            ForeignReferenceResolver strict = new ForeignReferenceResolver(index(cmp100(2)), 1.01, 0.90, 0.08, 5);
            ForeignReferenceResolver.Reference ref = new ForeignReferenceResolver.Reference(OTHER_LANDLORD, "OLD-C22", 2, 1, 2, 2,
                    "table_cell", Set.of("Answer"));
            ForeignReferenceResolver.Reference unknown = new ForeignReferenceResolver.Reference(OTHER_LANDLORD, "X", 99, 1, 2, 2,
                    "table_cell", Set.of("Answer"));
            ForeignReferenceResolver.Reference noCoordinates = new ForeignReferenceResolver.Reference(OTHER_LANDLORD, "Y", 2, null, null, null,
                    "html:td", Set.of("Answer"));

            List<ForeignReferenceResolver.Resolution> out = strict.resolve(c, "b1", "AID-202", List.of(ref, unknown, noCoordinates));

            assertEquals("LOW_SCORE", out.get(0).status());
            assertEquals("s-c22", out.get(0).siblingObjectId(), "the cell is still named, but it is not to be written");
            assertEquals("NOT_IN_KB", out.get(1).status());
            assertEquals("NOT_IN_KB", out.get(2).status());
        }
    }
}
