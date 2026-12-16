package com.knowledgecoach.kb.assigner.parentselector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbParentCatalogTest {

    /**
     * Build b1, document 1: one canonical table (2 rows, 2 columns, 4 cells, one paragraph) whose HTML twin
     * (cms id cms1) holds one input control; document 2 has no table. Build b2 holds a document that must stay invisible.
     */
    private static Path kb(Path dir) throws Exception {
        Path file = dir.resolve("kc_reference.db");
        String hash = "a".repeat(64);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', '" + hash + "', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b1', '2026-01-01', 'VALIDATING', 0, '" + hash + "')");
            s.executeUpdate("CREATE TABLE ref_document (document_id INTEGER, build_id TEXT, source_title TEXT, form_code TEXT, family TEXT,"
                    + " object_count INTEGER, control_count INTEGER, rule_count INTEGER)");
            s.executeUpdate("INSERT INTO ref_document VALUES (1, 'b1', 'Compilations', 'CMP-101', 'CMP', 30, 1, 4)");
            s.executeUpdate("INSERT INTO ref_document VALUES (2, 'b1', 'Audit', 'AUD-100', 'AUD', 5, 0, 0)");
            s.executeUpdate("INSERT INTO ref_document VALUES (3, 'b2', 'Other', 'OTH-1', 'OTH', 1, 0, 0)");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, document_id INTEGER, rule_id TEXT)");
            s.executeUpdate("INSERT INTO ref_rule_instance VALUES ('b1', 1, 'r1'), ('b1', 1, 'r1'), ('b1', 1, 'r2')");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER)");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (1, 'b1', 101)");
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, canonical_id TEXT,"
                    + " parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, table_ordinal INTEGER, row_ordinal INTEGER,"
                    + " cell_ordinal INTEGER, original_cms_id TEXT, normalized_text TEXT)");
            String insert = "INSERT INTO ref_document_object VALUES ";
            s.executeUpdate(insert + "(1, 'b1', 1, 'T1', NULL, 'table', 'CANONICAL', 1, NULL, NULL, 'cms1', NULL)");
            s.executeUpdate(insert + "(2, 'b1', 1, 'R1', 1, 'table_row', 'CANONICAL', 1, 1, NULL, NULL, NULL)");
            s.executeUpdate(insert + "(3, 'b1', 1, 'R2', 1, 'table_row', 'CANONICAL', 1, 2, NULL, NULL, NULL)");
            s.executeUpdate(insert + "(4, 'b1', 1, 'C11', 2, 'table_cell', 'CANONICAL', 1, 1, 1, NULL, NULL)");
            s.executeUpdate(insert + "(5, 'b1', 1, 'C12', 2, 'table_cell', 'CANONICAL', 1, 1, 2, NULL, NULL)");
            s.executeUpdate(insert + "(6, 'b1', 1, 'C21', 3, 'table_cell', 'CANONICAL', 1, 2, 1, NULL, NULL)");
            s.executeUpdate(insert + "(7, 'b1', 1, 'C22', 3, 'table_cell', 'CANONICAL', 1, 2, 2, NULL, NULL)");
            s.executeUpdate(insert + "(8, 'b1', 1, 'P1', 4, 'paragraph', 'CANONICAL', 1, NULL, NULL, NULL, 'review needed')");
            s.executeUpdate(insert + "(100, 'b1', 1, 'H1', NULL, 'html:table', 'HTML', NULL, NULL, NULL, 'cms1', NULL)");
            s.executeUpdate(insert + "(101, 'b1', 1, 'H2', 100, 'html:input', 'HTML', NULL, NULL, NULL, NULL, NULL)");
        }
        return file;
    }

    @Test
    void loadsTheDocumentsOfTheNamedBuildOnly(@TempDir Path dir) throws Exception {
        KbParentCatalog catalog = KbParentCatalog.load(KbDatabase.open(kb(dir)), "b1");
        assertEquals(2, catalog.documents().size());
        KbDocument first = catalog.documents().get(1);   // ordered by title: Audit, Compilations
        assertEquals("CMP-101", first.formCode());
        assertEquals(1, first.tables());
        assertEquals(30, first.objects());
        assertEquals(1, first.controls());
        assertEquals(4, first.ruleInstances());   // the document row's own rule_count
        assertEquals(2, first.ruleTypes());       // distinct rule ids among its rule instances
        assertEquals(0, catalog.documents().get(0).tables());
    }

    @Test
    void profilesCountRowsColumnsCellsControlsAndText(@TempDir Path dir) throws Exception {
        KbParentCatalog catalog = KbParentCatalog.load(KbDatabase.open(kb(dir)), "b1");
        assertEquals(1, catalog.tables(1).size());
        KbTableProfile table = catalog.tables(1).get(0);
        assertEquals("T1", table.id());
        assertEquals(2, table.rows());
        assertEquals(2, table.columns());
        assertEquals(4, table.cells());
        assertEquals(1, table.controls());
        assertEquals("review needed", table.normalizedText());
        assertTrue(catalog.tables(2).isEmpty());
    }
}
