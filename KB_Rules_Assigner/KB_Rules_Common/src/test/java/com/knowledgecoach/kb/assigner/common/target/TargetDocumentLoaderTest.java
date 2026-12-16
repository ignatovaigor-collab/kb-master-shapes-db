package com.knowledgecoach.kb.assigner.common.target;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TargetDocumentLoaderTest {

    /** Table T1 exists in Word and HTML (it has a drop-down); table W2 exists only in Word. */
    private static final String ENRICHED = """
            {
              "document": {"id": "AID-202", "landlord_uri": "landlord:aid-202"},
              "ground_truth_rules": [{"id": "secret"}],
              "objects": [
                {"id": "t1", "type": "table", "order_index": 1, "html_enrichment": {"cms_id": "cms-1"}},
                {"id": "r1", "type": "table_row", "parent_id": "t1", "order_index": 2},
                {"id": "c11", "type": "table_cell", "parent_id": "r1", "order_index": 3, "text": "Is a review needed?"},
                {"id": "c12", "type": "table_cell", "parent_id": "r1", "order_index": 4, "text": ""},
                {"id": "r2", "type": "table_row", "parent_id": "t1", "order_index": 5},
                {"id": "c21", "type": "table_cell", "parent_id": "r2", "order_index": 6, "text": "Partner"},
                {"id": "c22", "type": "table_cell", "parent_id": "r2", "order_index": 7, "text": "",
                 "html_enrichment": {"input_control": {"type": "singleSelect", "options": ["Yes", "No"]}}},
                {"id": "w2", "type": "table", "order_index": 8},
                {"id": "wr", "type": "table_row", "parent_id": "w2", "order_index": 9},
                {"id": "wc", "type": "table_cell", "parent_id": "wr", "order_index": 10, "text": "Word only"}
              ],
              "html_objects": [
                {"id": "h1", "tag": "TABLE", "document_order": 1, "attributes": {"id": "cms-1"}},
                {"id": "hr1", "tag": "TR", "parent_id": "h1", "document_order": 2},
                {"id": "hc11", "tag": "TD", "parent_id": "hr1", "document_order": 3},
                {"id": "ht11", "tag": "SPAN", "parent_id": "hc11", "document_order": 4, "node_value": "Is a review needed?"},
                {"id": "hc12", "tag": "TD", "parent_id": "hr1", "document_order": 5},
                {"id": "hr2", "tag": "TR", "parent_id": "h1", "document_order": 6},
                {"id": "hc21", "tag": "TD", "parent_id": "hr2", "document_order": 7},
                {"id": "ht21", "tag": "SPAN", "parent_id": "hc21", "document_order": 8, "node_value": "Partner"},
                {"id": "hc22", "tag": "TD", "parent_id": "hr2", "document_order": 9},
                {"id": "hs", "tag": "SELECT", "parent_id": "hc22", "document_order": 10},
                {"id": "ho1", "tag": "OPTION", "parent_id": "hs", "document_order": 11, "attributes": {"value": "Yes"}},
                {"id": "ho2", "tag": "OPTION", "parent_id": "hs", "document_order": 12, "attributes": {"value": "No"}}
              ]
            }""";

    private static Path write(Path dir, String name, String json) throws Exception {
        return Files.writeString(dir.resolve(name), json);
    }

    @Test
    void visibleHtmlTablesDefineTheOrdinalsAndWordOnlyTablesAreHidden(@TempDir Path dir) throws Exception {
        TargetDocument target = TargetDocumentLoader.load(write(dir, "AID-202_enriched.json", ENRICHED), "Compilations");
        assertEquals("AID-202", target.documentCode());
        assertEquals(1, target.tables().size());
        TargetTable table = target.tables().get(0);
        assertEquals(1, table.ordinal());
        assertEquals("t1", table.id());
        assertEquals(2, table.rows().size());
        assertEquals(2, table.rows().get(0).cells().size());
    }

    @Test
    void answerKeyIsRemovedAndReported(@TempDir Path dir) throws Exception {
        TargetDocument target = TargetDocumentLoader.load(write(dir, "AID-202_enriched.json", ENRICHED), "Compilations");
        assertTrue(target.groundTruthRemoved());
        assertFalse(target.sanitizedJson().contains("ground_truth_rules"));
        assertFalse(target.sanitizedJson().contains("secret"));
    }

    @Test
    void controlsAndRowRolesComeFromTheWordAndHtmlLayers(@TempDir Path dir) throws Exception {
        TargetDocument target = TargetDocumentLoader.load(write(dir, "AID-202_enriched.json", ENRICHED), "Compilations");
        TargetTable table = target.tables().get(0);
        assertEquals("HEADER", table.rows().get(0).role());
        assertEquals("INPUT", table.rows().get(1).role());
        TargetControl control = table.rows().get(1).cells().get(1).controls().get(0);
        assertEquals("singleSelect", control.type());
        assertEquals(List.of("Yes", "No"), control.options());
        assertEquals("partner", table.cell(2, 1).text());   // cell text is normalized to lower case
        assertEquals(null, table.cell(3, 1));
    }

    @Test
    void profilesCountRowsCellsControlsAndNormalizeText(@TempDir Path dir) throws Exception {
        List<TargetTableProfile> profiles =
                TargetDocumentLoader.tableProfiles(write(dir, "AID-202_enriched.json", ENRICHED), "Compilations");
        assertEquals(1, profiles.size());
        TargetTableProfile profile = profiles.get(0);
        assertEquals(2, profile.rows());
        assertEquals(2, profile.columns());
        assertEquals(4, profile.cells());
        assertEquals(1, profile.controls());
        assertEquals("is a review needed? partner", profile.normalizedText());
        assertEquals("is a review needed?", profile.label());
    }

    @Test
    void aTargetThatIsNotAJsonObjectIsRejected(@TempDir Path dir) throws Exception {
        Path file = write(dir, "X-1_enriched.json", "[1, 2]");
        assertThrows(IllegalArgumentException.class, () -> TargetDocumentLoader.load(file, "Compilations"));
    }

    @Test
    void theCodeFallsBackToTheFileNameWhenTheDocumentHasNoValidId(@TempDir Path dir) throws Exception {
        Path file = write(dir, "KBC-902A_enriched.json", "{\"document\": {\"id\": \"not a code\"}}");
        assertEquals("KBC-902A", TargetDocumentLoader.load(file, null).documentCode());
    }
}
