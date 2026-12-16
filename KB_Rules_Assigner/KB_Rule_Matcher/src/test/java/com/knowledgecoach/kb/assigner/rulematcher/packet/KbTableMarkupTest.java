package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbTableMarkupTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Connection db;
    private int sequence = 0;

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    /**
     * Table 1 of document 5 (build b1) has rows 1 to 7: a header, a question with a drop-down, its follow-up with an amount, a row
     * whose parent is unknown, a grandchild of row 2, a row whose parent comes after it, and a row with that late parent.
     * Table 2 has a row whose parent is a row of table 1. Build b0 holds another row with the cms id of row 2.
     */
    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("kc_reference.db"));
        try (Statement s = db.createStatement()) {
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, original_cms_id TEXT,"
                    + " canonical_id TEXT, parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, sequence_index INTEGER,"
                    + " table_ordinal INTEGER, row_ordinal INTEGER, cell_ordinal INTEGER, displayed_text TEXT, normalized_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_object_attribute (build_id TEXT, object_pk INTEGER, attribute_name TEXT, attribute_value TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER, control_type TEXT, raw_control_json TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_option (build_id TEXT, control_pk INTEGER, option_position INTEGER, option_text TEXT)");
            String[] texts = {"Question", "Is it so?", "Why not?", "Other", "Deep", "Early", "Late"};
            for (int r = 1; r <= 7; r++) {
                object(100 + r, "b1", "row" + r, "table_row", "CANONICAL", 1, r, null, null);
                object(200 + r, "b1", "row" + r, "html:tr", "HTML", null, null, null, null);
                int cell = 300 + r * 10;
                object(cell, "b1", null, "table_cell", "CANONICAL", 1, r, 1, null);
                object(cell + 1, "b1", null, "paragraph", "CANONICAL", 1, r, 1, texts[r - 1]);
                if (r <= 3) object(cell + 2, "b1", r == 2 ? "sel" : r == 3 ? "amount" : null, "table_cell", "CANONICAL", 1, r, 2, null);
            }
            object(400, "b1", "sel", "html:td", "HTML", null, null, null, null);
            object(401, "b1", "amount", "html:td", "HTML", null, null, null, null);
            object(500, "b1", "t2row", "table_row", "CANONICAL", 2, 1, null, null);
            object(501, "b1", "t2row", "html:tr", "HTML", null, null, null, null);
            object(502, "b1", null, "table_cell", "CANONICAL", 2, 1, 1, null);
            object(503, "b1", null, "paragraph", "CANONICAL", 2, 1, 1, "Other table");
            object(600, "b0", "row2", "table_row", "CANONICAL", 1, 9, null, null);
            s.executeUpdate("INSERT INTO ref_input_control VALUES (1, 'b1', 400, 'singleSelect', '{\"attributes\":{\"data-multiple\":\"\"}}')");
            s.executeUpdate("INSERT INTO ref_input_option VALUES ('b1', 1, 1, 'Yes')");
            s.executeUpdate("INSERT INTO ref_input_option VALUES ('b1', 1, 2, 'No')");
            s.executeUpdate("INSERT INTO ref_input_control VALUES (2, 'b1', 401, 'number', '{\"attributes\":{\"data-type\":\"currency\"}}')");
            attribute(203, "data-row-level", "1");
            attribute(203, "data-row-parent", "row2");
            attribute(204, "data-row-level", "1");
            attribute(204, "data-row-parent", "gone");
            attribute(205, "data-row-level", "x");
            attribute(205, "data-row-parent", "row3");
            attribute(206, "data-row-parent", "row7");
            attribute(501, "data-row-parent", "row1");
        }
    }

    private void attribute(int objectPk, String name, String value) throws Exception {
        try (Statement s = db.createStatement()) {
            s.executeUpdate("INSERT INTO ref_object_attribute VALUES ('b1', " + objectPk + ", '" + name + "', '" + value + "')");
        }
    }

    private void object(int pk, String build, String cms, String type, String layer, Integer table, Integer row, Integer cell, String text) throws Exception {
        try (Statement s = db.createStatement()) {
            s.executeUpdate("INSERT INTO ref_document_object VALUES (" + pk + ", '" + build + "', 5, " + (cms == null ? "NULL" : "'" + cms + "'")
                    + ", 'K" + pk + "', NULL, '" + type + "', '" + layer + "', " + (++sequence) + ", " + (table == null ? "NULL" : table) + ", "
                    + (row == null ? "NULL" : row) + ", " + (cell == null ? "NULL" : cell) + ", "
                    + (text == null ? "NULL" : "'" + text + "'") + ", " + (text == null ? "NULL" : "'" + text + "'") + ")");
        }
    }

    @Test
    void aTableCarriesRowLevelsParentsAndTheKindOfEachCellsControl() throws Exception {
        JsonNode table = new KbTableMarkup(db, "b1", 5, MAPPER).table(1);

        assertEquals(1, table.path("kbT").asInt());
        assertEquals(7, table.path("rows").size());
        JsonNode header = table.path("rows").get(0);
        assertEquals(0, header.path("level").asInt());
        assertFalse(header.has("parentR"));
        assertEquals("[{\"C\":1,\"text\":\"Question\"}]", header.path("cells").toString());

        JsonNode question = table.path("rows").get(1);
        assertEquals("[{\"C\":1,\"text\":\"Is it so?\"},{\"C\":2,\"control\":{\"kind\":\"SELECT\",\"multiple\":true,\"options\":[\"Yes\",\"No\"]}}]",
                question.path("cells").toString());

        JsonNode followUp = table.path("rows").get(2);
        assertEquals(1, followUp.path("level").asInt());
        assertEquals(2, followUp.path("parentR").asInt());
        assertEquals("NUMBER_CURRENCY", followUp.path("cells").get(1).path("control").path("kind").asText());
    }

    @Test
    void theLevelIsTheDepthOfTheParentChainNotTheLevelAttribute() throws Exception {
        JsonNode grandchild = new KbTableMarkup(db, "b1", 5, MAPPER).table(1).path("rows").get(4);

        assertEquals("Deep", grandchild.path("cells").get(0).path("text").asText());
        assertEquals(2, grandchild.path("level").asInt());
        assertEquals(3, grandchild.path("parentR").asInt());
    }

    @Test
    void aRowWhoseParentIsUnknownLaterOrInAnotherTableCountsAsTopLevel() throws Exception {
        KbTableMarkup markup = new KbTableMarkup(db, "b1", 5, MAPPER);
        JsonNode unknown = markup.table(1).path("rows").get(3);
        JsonNode later = markup.table(1).path("rows").get(5);
        JsonNode otherTable = markup.table(2).path("rows").get(0);

        for (JsonNode row : new JsonNode[] {unknown, later, otherTable}) {
            assertEquals(0, row.path("level").asInt(), row.toString());
            assertFalse(row.has("parentR"), row.toString());
        }
        assertEquals("[{\"C\":1,\"text\":\"Other\"}]", unknown.path("cells").toString());
        assertEquals("[{\"C\":1,\"text\":\"Other table\"}]", otherTable.path("cells").toString());
    }

    @Test
    void aTableOfAnotherDocumentOrBuildIsEmpty() throws Exception {
        assertEquals(0, new KbTableMarkup(db, "b1", 6, MAPPER).table(1).path("rows").size());
        assertEquals(0, new KbTableMarkup(db, "b9", 5, MAPPER).table(1).path("rows").size());
    }

    @Test
    void theKindFollowsTheElementAttributesNotOnlyTheControlType() {
        assertEquals("TEXT", KbSource.markupKind("text", MAPPER.createObjectNode()));
        assertEquals("SIGNOFF", KbSource.markupKind("signoff", MAPPER.createObjectNode()));
        assertEquals("DATE", KbSource.markupKind("date", MAPPER.createObjectNode()));
        assertEquals("SELECT", KbSource.markupKind("multiSelect", MAPPER.createObjectNode()));
        assertEquals("NUMBER", KbSource.markupKind("number", MAPPER.createObjectNode()));
        assertEquals("NUMBER_PERCENTAGE", KbSource.markupKind("number", MAPPER.createObjectNode().put("data-type", "percentage")));
        assertEquals("TARGET", KbSource.markupKind("target", MAPPER.createObjectNode()));
        assertEquals("TARGET_DRILL", KbSource.markupKind("target", MAPPER.createObjectNode().put("data-drill-down", "")));
        assertEquals("CHECKBOX", KbSource.markupKind("checkbox", MAPPER.createObjectNode()));
    }
}
