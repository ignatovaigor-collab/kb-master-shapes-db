package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PacketBuilderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TARGET = """
            {"document": {"id": "X-1"},
             "html_objects": [
               {"id": "h1", "tag": "TABLE", "document_order": 1},
               {"id": "hr1", "tag": "TR", "parent_id": "h1", "document_order": 2},
               {"id": "hc11", "tag": "TD", "parent_id": "hr1", "document_order": 3},
               {"id": "ht11", "tag": "SPAN", "parent_id": "hc11", "document_order": 4, "node_value": "Question"},
               {"id": "hc12", "tag": "TD", "parent_id": "hr1", "document_order": 5},
               {"id": "hr2", "tag": "TR", "parent_id": "h1", "document_order": 6},
               {"id": "hc21", "tag": "TD", "parent_id": "hr2", "document_order": 7},
               {"id": "ht21", "tag": "SPAN", "parent_id": "hc21", "document_order": 8, "node_value": "Partner"},
               {"id": "hc22", "tag": "TD", "parent_id": "hr2", "document_order": 9}
             ]}""";
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Rule one", "descriptionText": "does a thing",
              "parameterGroups": [{"name": "", "canRepeat": false, "parameters": [
                {"parameterName": "Value Source", "parameterType": "cell", "canBeNull": false, "instruction": "pick a cell"}]}]}]}""";
    private static final String CARDS = """
            # Cards

            ## Per-rule context segments

            ## 1. Rule one
            **Rule ID:** `R1`
            Detector status:** `ok`

            ### Tier 3 additional context
            ```text
            Card text for rule one.
            ```
            """;

    private Path dir;
    private KbDatabase kb;

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        dir = temp;
        Path file = temp.resolve("kc_reference.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'c', 'now')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, form_code TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 5, 'AID-201')");
            s.executeUpdate("CREATE TABLE ref_document_object (object_pk INTEGER, build_id TEXT, document_id INTEGER, original_cms_id TEXT,"
                    + " canonical_id TEXT, parent_object_pk INTEGER, object_type TEXT, source_layer TEXT, sequence_index INTEGER,"
                    + " table_ordinal INTEGER, row_ordinal INTEGER, cell_ordinal INTEGER, displayed_text TEXT, normalized_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_control (control_pk INTEGER, build_id TEXT, object_pk INTEGER, control_type TEXT)");
            s.executeUpdate("CREATE TABLE ref_input_option (build_id TEXT, control_pk INTEGER, option_position INTEGER, option_text TEXT)");
            s.executeUpdate("CREATE TABLE ref_comment (comment_pk INTEGER, build_id TEXT, document_id INTEGER, raw_comment_json TEXT)");
            String[][] cells = {{"1", "1", "Question"}, {"1", "2", ""}, {"2", "1", "Partner"}, {"2", "2", "Yes"}};
            int pk = 1;
            for (String[] cell : cells) {
                s.executeUpdate("INSERT INTO ref_document_object VALUES (" + pk + ", 'b1', 5, NULL, 'C" + pk + "', NULL, 'table_cell',"
                        + " 'CANONICAL', " + pk + ", 1, " + cell[0] + ", " + cell[1] + ", NULL, NULL)");
                pk++;
                s.executeUpdate("INSERT INTO ref_document_object VALUES (" + pk + ", 'b1', 5, NULL, 'P" + pk + "', NULL, 'paragraph',"
                        + " 'CANONICAL', " + pk + ", 1, " + cell[0] + ", " + cell[1] + ", '" + cell[2] + "', '" + cell[2] + "')");
                pk++;
            }
            // a table of another build must not leak into the packet
            s.executeUpdate("INSERT INTO ref_document_object VALUES (99, 'b0', 5, NULL, 'X', NULL, 'paragraph', 'CANONICAL', 1, 1, 2, 2, 'OTHER', 'OTHER')");
        }
        kb = KbDatabase.open(file);
        Files.writeString(temp.resolve("X-1_enriched.json"), TARGET);
        Files.writeString(temp.resolve("Rule_Catalog.json"), CATALOG);
        Files.writeString(temp.resolve("cards.md"), CARDS);
    }

    private RunView run() throws Exception {
        ObjectNode root = (ObjectNode) MAPPER.readTree("""
                {"placements": [
                  {"ruleId": "R1", "ruleName": "Rule one", "sourceRuleInstanceId": "RI-1", "parameters": [
                    {"groupPosition": 1, "parameterPosition": 1, "repetitionIndex": 0, "role": "Value Source", "roleKind": "SOURCE",
                     "sourceObjectId": null, "alignmentEvidence": {"sourceTableOrdinal": 1, "sourceRowOrdinal": 2, "sourceCellOrdinal": 2}},
                    {"groupPosition": 1, "parameterPosition": 2, "repetitionIndex": 0, "role": "Entity", "roleKind": "VALUE",
                     "sourceObjectId": null, "alignmentEvidence": {}}]},
                  {"ruleId": "R1", "ruleName": "Rule one", "sourceRuleInstanceId": null, "parameters": [
                    {"groupPosition": 1, "parameterPosition": 1, "repetitionIndex": 0, "role": "Source", "roleKind": "SOURCE",
                     "sourceObjectId": null, "alignmentEvidence": {"recipeKey": "k"}}]}
                ]}""");
        return new RunView("r1", "X-1", "b1", 5L, "CONFIRMED", root);
    }

    private List<PacketSource.Chunk> chunks() throws Exception {
        PacketBuilder builder = new PacketBuilder(kb, dir.resolve("X-1_enriched.json"),
                dir.resolve("Rule_Catalog.json"), dir.resolve("cards.md"), MAPPER);
        return builder.chunks("X-1", run());
    }

    @Test
    void thePacketHoldsTheTargetGridTheParentsSourceTableAndTheRuleContext() throws Exception {
        List<PacketSource.Chunk> chunks = chunks();
        assertEquals(1, chunks.size());
        assertEquals("X-1_kz_chunk01", chunks.get(0).name());
        JsonNode packet = chunks.get(0).packet();
        assertEquals("X-1", packet.path("document").path("code").asText());
        assertEquals("[[\"Question\",\"\"],[\"Partner\",\"\"]]", packet.path("targetTables").get(0).path("rows").toString());
        assertEquals("[[\"Question\",\"\"],[\"Partner\",\"Yes\"]]", packet.path("kbSourceTables").get(0).path("rows").toString());
        assertEquals("Rule one", packet.path("ruleDefinitions").path("R1").path("name").asText());
        assertEquals("Card text for rule one.", packet.path("ruleDefinitions").path("R1").path("tier3").asText());
        assertEquals(0, packet.path("targetDocumentComments").size());
    }

    @Test
    void anItemNamesTheKbCellOfEachLocationParameterAndRecipeOnlyPlacementsAreSkipped() throws Exception {
        JsonNode packet = chunks().get(0).packet();
        assertEquals(List.of("X-1-001"), chunks().get(0).itemIds());
        JsonNode item = packet.path("items").get(0);
        JsonNode location = item.path("locationParameters").get(0);
        assertEquals("g1.p1.r0", location.path("key").asText());
        assertEquals("Value Source", location.path("role").asText());
        assertEquals("{\"T\":1,\"R\":2,\"C\":2}", location.path("kbAt").toString());
        assertEquals("Yes", location.path("kbCellText").asText());
        assertEquals("[\"Partner\",\"Yes\"]", location.path("kbRowCells").toString());
        assertTrue(location.path("kbControl").isNull());
        assertEquals("g1.p2.r0", item.path("preservedParameters").get(0).path("key").asText());
        assertTrue(!location.has("kbSourceOutsideDocument"));
    }

    private JsonNode firstPacket(ObjectNode run) throws Exception {
        PacketBuilder builder = new PacketBuilder(kb, dir.resolve("X-1_enriched.json"),
                dir.resolve("Rule_Catalog.json"), dir.resolve("cards.md"), MAPPER);
        return builder.chunks("X-1", new RunView("r1", "X-1", "b1", 5L, "CONFIRMED", run)).get(0).packet();
    }

    @Test
    void aParameterTheEngineKeptAsAnExternalReferenceHasNoKbCellAndNamesTheOtherForm() throws Exception {
        sql("INSERT INTO ref_document VALUES ('b1', 6, 'AID-301')",
                "INSERT INTO ref_document_object VALUES (30, 'b1', 6, NULL, 'Z', NULL, 'table_cell', 'CANONICAL', 1, 4, 9, 9, NULL, NULL)");
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("role", "Answer").put("mappingMethod", "PRESERVE_EXTERNAL_REFERENCE").put("sourceObjectPk", 30);
        ((ObjectNode) parameter.path("alignmentEvidence")).put("sourceTableOrdinal", 1).put("sourceObjectType", "table_cell");

        JsonNode packet = firstPacket(run);

        JsonNode location = packet.path("items").get(0).path("locationParameters").get(0);
        assertEquals("Answer", location.path("role").asText(), "any role, not only Value Source");
        assertTrue(location.path("kbSourceOutsideDocument").asBoolean());
        assertEquals("AID-301", location.path("kbSourceForm").asText());
        assertTrue(location.path("kbAt").isNull() && location.path("kbCellText").isNull() && location.path("kbControl").isNull());
        assertEquals(0, packet.path("kbSourceTables").size(), "ordinal 1 is the other form's table, so it does not enter kbSourceTables");
    }

    @Test
    void anExternalReferenceWithoutAKnownObjectHasANullFormAndCoordinatesAloneNoLongerFlagAValueSource() throws Exception {
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        ((ObjectNode) parameter.path("alignmentEvidence")).put("sourceRowOrdinal", 7);

        JsonNode beyond = firstPacket(run).path("items").get(0).path("locationParameters").get(0);
        assertTrue(!beyond.has("kbSourceOutsideDocument"), "only the engine's mapping method says a reference is external");

        parameter.put("mappingMethod", "PRESERVE_EXTERNAL_REFERENCE");
        JsonNode external = firstPacket(run).path("items").get(0).path("locationParameters").get(0);
        assertTrue(external.path("kbSourceOutsideDocument").asBoolean());
        assertTrue(external.path("kbSourceForm").isNull());
    }

    @Test
    void aKbColumnIsDescribedByItsPositionAndTheCellsOfItsColumn() throws Exception {
        sql(html(50, "T50", null, "html:table", 0, null), html(51, "G51", 50, "html:colgroup", 0, null),
                html(52, "COL1", 51, "html:col", 0, null), html(53, "COL2", 51, "html:col", 1, null),
                html(54, "B54", 50, "html:tbody", 1, null), html(55, "R55", 54, "html:tr", 0, null), html(56, "R56", 54, "html:tr", 1, null),
                html(57, "D57", 55, "html:td", 0, null), html(58, "D58", 55, "html:td", 1, null),
                html(59, "D59", 56, "html:td", 0, null), html(60, "D60", 56, "html:td", 1, null),
                html(61, "X61", 57, "html:TextNode", 0, "Question"), html(62, "X62", 58, "html:TextNode", 0, "Answer"),
                html(63, "X63", 59, "html:TextNode", 0, "Partner"), html(64, "X64", 60, "html:TextNode", 0, "Yes"));
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", "COL2").putObject("alignmentEvidence").put("sourceObjectType", "html:col");

        JsonNode location = firstPacket(run).path("items").get(0).path("locationParameters").get(0);

        assertTrue(location.path("kbAt").isNull());
        JsonNode column = location.path("kbHtmlColumn");
        assertEquals(2, column.path("thisColumn").asInt());
        assertEquals(2, column.path("columnsInTable").asInt());
        assertEquals(2, column.path("rowsInTable").asInt());
        assertEquals("{\"row\":1,\"label\":\"Question\",\"text\":\"Answer\",\"control\":null}", column.path("rows").get(0).toString());
        assertEquals("Yes", column.path("rows").get(1).path("text").asText());
        assertTrue(column.path("tablesAround").isMissingNode(), "a column with text needs no neighbouring tables");
    }

    @Test
    void aColumnIsFoundAcrossColgroupsInATableWithAHeadAndTheFirstControlBeyondTheSampleIsAdded() throws Exception {
        List<String> inserts = new java.util.ArrayList<>(List.of(
                html(70, "T70", null, "html:table", 0, null), html(71, "G71", 70, "html:colgroup", 0, null),
                html(74, "G74", 70, "html:colgroup", 1, null), html(72, "K72", 71, "html:col", 0, null),
                html(73, "K73", 71, "html:col", 1, null), html(75, "K75", 74, "html:col", 0, null),
                html(76, "H76", 70, "html:thead", 0, null), html(81, "B81", 70, "html:tbody", 1, null)));
        int[][] rows = {{77, 76, 3}, {82, 81, 3}, {86, 81, 2}, {89, 81, 3}, {93, 81, 3}};
        String[][] texts = {{"H1", "H2", "H3"}, {"a1", "a2", "a3"}, {"b1", "b2"}, {"c1", "c2", "c3"}, {"d1", "d2", "d3"}};
        int pk = 200;
        for (int r = 0; r < rows.length; r++) {
            inserts.add(html(rows[r][0], "R" + rows[r][0], rows[r][1], "html:tr", r == 0 ? 0 : r - 1, null));
            for (int c = 0; c < rows[r][2]; c++) {
                int td = rows[r][0] + 1 + c;
                inserts.add(html(td, "E" + td, rows[r][0], "html:td", c, null));
                if (c < texts[r].length) inserts.add(html(pk++, "X" + pk, td, "html:TextNode", 0, texts[r][c]));
            }
        }
        inserts.add("INSERT INTO ref_input_control VALUES (900, 'b1', 96, 'text')");
        sql(inserts.toArray(new String[0]));
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", "K75").putObject("alignmentEvidence").put("sourceObjectType", "html:col");

        JsonNode column = firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlColumn");

        assertEquals(3, column.path("thisColumn").asInt());
        assertEquals(3, column.path("columnsInTable").asInt(), "the columns of both colgroups count");
        assertEquals(5, column.path("rowsInTable").asInt(), "the head row counts");
        JsonNode sample = column.path("rows");
        assertEquals(4, sample.size());
        assertEquals("H3", sample.get(0).path("text").asText());
        assertEquals("a3", sample.get(1).path("text").asText());
        assertTrue(sample.get(2).path("text").isNull(), "the row has no cell in this column");
        assertEquals(5, sample.get(3).path("row").asInt());
        assertTrue(sample.get(3).path("control").isObject());
    }

    @Test
    void aTableWithNoBodyElementHasItsRowsReadFromTheTable() throws Exception {
        sql(html(50, "T50", null, "html:table", 0, null), html(51, "G51", 50, "html:colgroup", 0, null),
                html(52, "COL1", 51, "html:col", 0, null), html(55, "R55", 50, "html:tr", 0, null), html(57, "D57", 55, "html:td", 0, null),
                html(61, "X61", 57, "html:TextNode", 0, "Only"));
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", "COL1").putObject("alignmentEvidence").put("sourceObjectType", "html:col");

        JsonNode column = firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlColumn");

        assertEquals(1, column.path("rowsInTable").asInt());
        assertEquals("Only", column.path("rows").get(0).path("text").asText());
    }

    @Test
    void aBlankColumnAlsoGetsTheTablesBeforeAndAfterItsTableAndAColumnWithTextDoesNot() throws Exception {
        sql(html(300, "T300", null, "html:table", 300, null), html(301, "R301", 300, "html:tr", 0, null),
                html(302, "D302", 301, "html:td", 0, null), html(303, "D303", 301, "html:td", 1, null),
                html(304, "X304", 302, "html:TextNode", 0, "Finding"), html(305, "X305", 303, "html:TextNode", 0, "Amount"),
                html(310, "T310", null, "html:table", 310, null), html(311, "G311", 310, "html:colgroup", 0, null),
                html(312, "COLB", 311, "html:col", 0, null), html(313, "R313", 310, "html:tr", 1, null), html(314, "D314", 313, "html:td", 0, null),
                html(320, "T320", null, "html:table", 320, null), html(321, "R321", 320, "html:tr", 0, null),
                html(322, "D322", 321, "html:td", 0, null), html(323, "X323", 322, "html:TextNode", 0, "Summary"));
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", "COLB").putObject("alignmentEvidence").put("sourceObjectType", "html:col");

        JsonNode around = firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlColumn").path("tablesAround");

        assertEquals(2, around.path("tableNumber").asInt());
        assertEquals(3, around.path("tablesInDocument").asInt());
        assertEquals("{\"rows\":1,\"cols\":2,\"firstRow\":[\"Finding\",\"Amount\"]}", around.path("previous").toString());
        assertEquals("{\"rows\":1,\"cols\":1,\"firstRow\":[\"Summary\"]}", around.path("next").toString());
    }

    private JsonNode aroundColumn(String columnId) throws Exception {
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", columnId).putObject("alignmentEvidence").put("sourceObjectType", "html:col");
        return firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlColumn").path("tablesAround");
    }

    @Test
    void theFirstAndLastBlankTablesHaveOnlyOneNeighbourAndANestedTableIsNotCounted() throws Exception {
        sql(html(500, "T500", null, "html:table", 500, null), html(501, "G501", 500, "html:colgroup", 0, null),
                html(502, "COLF", 501, "html:col", 0, null), html(503, "R503", 500, "html:tr", 0, null), html(504, "D504", 503, "html:td", 0, null),
                html(510, "T510", null, "html:table", 510, null), html(511, "R511", 510, "html:tr", 0, null),
                html(512, "D512", 511, "html:td", 0, null), html(513, "X513", 512, "html:TextNode", 0, "Middle"),
                html(514, "T514", 512, "html:table", 514, null), html(515, "R515", 514, "html:tr", 0, null), html(516, "D516", 515, "html:td", 0, null),
                html(520, "T520", null, "html:table", 520, null), html(521, "G521", 520, "html:colgroup", 0, null),
                html(522, "COLL", 521, "html:col", 0, null), html(523, "R523", 520, "html:tr", 0, null), html(524, "D524", 523, "html:td", 0, null));

        JsonNode first = aroundColumn("COLF");
        JsonNode last = aroundColumn("COLL");

        assertEquals(3, first.path("tablesInDocument").asInt(), "the table inside a cell is not a table of the document");
        assertEquals(1, first.path("tableNumber").asInt());
        assertTrue(first.path("previous").isMissingNode());
        assertEquals("[\"Middle\"]", first.path("next").path("firstRow").toString());
        assertEquals(3, last.path("tableNumber").asInt());
        assertTrue(last.path("next").isMissingNode());
        assertEquals("[\"Middle\"]", last.path("previous").path("firstRow").toString());
    }

    @Test
    void theCellOfA1x1TableIsPlacedInTheRunOfConsecutive1x1TablesAndAnOrdinaryRowGetsNoSuchView() throws Exception {
        sql(html(600, "T600", null, "html:table", 600, null), html(601, "R601", 600, "html:tr", 0, null),
                html(602, "D602", 601, "html:td", 0, null), html(603, "D603", 601, "html:td", 1, null),
                html(604, "X604", 602, "html:TextNode", 0, "Findings"), html(605, "X605", 603, "html:TextNode", 0, "Amount"),
                html(610, "T610", null, "html:table", 610, null), html(611, "R611", 610, "html:tr", 0, null), html(612, "D612", 611, "html:td", 0, null),
                html(620, "T620", null, "html:table", 620, null), html(621, "R621", 620, "html:tr", 0, null), html(622, "TDSRC", 621, "html:td", 0, null),
                html(630, "T630", null, "html:table", 630, null), html(631, "R631", 630, "html:tr", 0, null), html(632, "D632", 631, "html:td", 0, null),
                html(640, "T640", null, "html:table", 640, null), html(641, "R641", 640, "html:tr", 0, null),
                html(642, "D642", 641, "html:td", 0, null), html(643, "X643", 642, "html:TextNode", 0, "End"), html(644, "D644", 641, "html:td", 1, null));
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", "TDSRC").putObject("alignmentEvidence").put("sourceObjectType", "html:td");

        JsonNode around = firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlRow").path("tablesAround");

        JsonNode inRun = around.path("runOf1x1Tables");
        assertEquals(3, around.path("tableNumber").asInt());
        assertEquals(2, inRun.path("position").asInt());
        assertEquals(3, inRun.path("length").asInt());
        assertEquals("[\"Findings\",\"Amount\"]", inRun.path("tableBefore").path("firstRow").toString());
        assertEquals("[\"End\",\"\"]", inRun.path("tableAfter").path("firstRow").toString());

        parameter.put("sourceObjectId", "D603");
        JsonNode ordinary = firstPacket(run).path("items").get(0).path("locationParameters").get(0).path("kbHtmlRow");
        assertTrue(ordinary.path("tablesAround").isMissingNode(), "a table with two cells is not a 1x1 table");
    }

    private JsonNode sectionView(String sourceId) throws Exception {
        ObjectNode run = (ObjectNode) run().json();
        ObjectNode parameter = (ObjectNode) run.path("placements").get(0).path("parameters").get(0);
        parameter.put("sourceObjectId", sourceId).putObject("alignmentEvidence").put("sourceObjectType", "section");
        JsonNode location = firstPacket(run).path("items").get(0).path("locationParameters").get(0);
        assertTrue(location.path("kbAt").isNull());
        assertEquals("section", location.path("kbSourceKind").asText());
        return location.path("kbHtmlSection");
    }

    private static String sectionRow(int pk, String id, Integer parent, String type, int sequence, String text, String raw) {
        return "INSERT INTO ref_document_object (object_pk, build_id, document_id, canonical_id, parent_object_pk, object_type, source_layer,"
                + " sequence_index, displayed_text, raw_object_json) VALUES (" + pk + ", 'b1', 5, '" + id + "', " + parent + ", '" + type
                + "', 'HTML', " + sequence + ", " + (text == null ? "NULL" : "'" + text + "'") + ", " + (raw == null ? "NULL" : "'" + raw + "'") + ")";
    }

    @Test
    void aSectionTargetIsDescribedByTheParagraphsAndTablesThatCarryItsIdAndTheTextBeforeThem() throws Exception {
        String carries = "{\"attributes\":{\"data-section-part-id\":\"outer abc\"}}";
        String other = "{\"attributes\":{\"data-section-part-id\":\"other\"}}";
        sql("ALTER TABLE ref_document_object ADD COLUMN raw_object_json TEXT",
                sectionRow(400, "section::abc", null, "section", 400, null, null),
                sectionRow(410, "D410", null, "html:div", 410, null, null),
                sectionRow(411, "P411", 410, "html:p", 411, null, other), sectionRow(412, "X412", 411, "html:TextNode", 412, "Heading", null),
                sectionRow(413, "P413", 410, "html:p", 413, null, carries), sectionRow(414, "X414", 413, "html:TextNode", 414, "Rationale text", null),
                sectionRow(415, "T415", 410, "html:table", 415, null, carries), sectionRow(416, "R416", 415, "html:tr", 416, null, null),
                sectionRow(417, "D417", 416, "html:td", 417, null, null), sectionRow(418, "X418", 417, "html:TextNode", 418, "Reason", null),
                sectionRow(419, "N419", 410, "html:DataNode", 419, null, "{\"attributes\":{\"#data\":\"data-section-part-id abc\"}}"),
                sectionRow(420, "P420", 410, "html:p", 420, null, carries));

        JsonNode section = sectionView("section::abc");

        assertEquals(3, section.path("elements").asInt(), "a data node that merely mentions the id is not a part, a blank element is");
        assertEquals(2, section.path("parts").size(), "the blank element is not shown");
        assertEquals("{\"kind\":\"p\",\"text\":\"Rationale text\"}", section.path("parts").get(0).toString());
        assertEquals("{\"kind\":\"table\",\"rows\":1,\"cols\":1,\"firstRow\":[\"Reason\"]}", section.path("parts").get(1).toString());
        assertEquals("Heading", section.path("textBefore").asText());
    }

    @Test
    void aSectionShowsAtMostFourParts() throws Exception {
        String carries = "{\"attributes\":{\"data-section-part-id\":\"abc\"}}";
        List<String> inserts = new java.util.ArrayList<>(List.of("ALTER TABLE ref_document_object ADD COLUMN raw_object_json TEXT",
                sectionRow(410, "D410", null, "html:div", 410, null, null)));
        for (int n = 0; n < 6; n++) {
            inserts.add(sectionRow(420 + 2 * n, "P" + n, 410, "html:p", 420 + 2 * n, null, carries));
            inserts.add(sectionRow(421 + 2 * n, "X" + n, 420 + 2 * n, "html:TextNode", 421 + 2 * n, "Part " + n, null));
        }
        sql(inserts.toArray(new String[0]));

        JsonNode section = sectionView("section::abc");

        assertEquals(6, section.path("elements").asInt());
        assertEquals(4, section.path("parts").size());
        assertEquals("Part 3", section.path("parts").get(3).path("text").asText());
    }

    @Test
    void aSectionWithNoElementInTheKbDocumentIsSaidToBeEmpty() throws Exception {
        sql("ALTER TABLE ref_document_object ADD COLUMN raw_object_json TEXT");

        JsonNode section = sectionView("section::none");

        assertEquals(0, section.path("elements").asInt());
        assertEquals(0, section.path("parts").size());
        assertTrue(section.path("textBefore").isMissingNode());
    }

    private static String html(int pk, String id, Integer parent, String type, int sequence, String text) {
        return "INSERT INTO ref_document_object VALUES (" + pk + ", 'b1', 5, NULL, '" + id + "', " + parent + ", '" + type + "', 'HTML', "
                + sequence + ", NULL, NULL, NULL, " + (text == null ? "NULL" : "'" + text + "'") + ", NULL)";
    }

    private void sql(String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("kc_reference.db")); Statement s = c.createStatement()) {
            for (String statement : statements) s.executeUpdate(statement);
        }
    }

    private static String comment(int pk, String build, int document, String text, String anchor) {
        return "INSERT INTO ref_comment VALUES (" + pk + ", '" + build + "', " + document + ", '{\"id\":\"c" + pk + "\",\"text\":\"" + text
                + "\",\"functional_type\":\"INSTRUCTION\",\"anchors\":[{" + anchor + "}]}')";
    }

    /** The comments the model gets for the value-source cell (canonical id C7) of the parent document 5 of build b1. */
    private JsonNode commentsOfTheValueSource() throws Exception {
        ObjectNode run = (ObjectNode) run().json();
        ((ObjectNode) run.path("placements").get(0).path("parameters").get(0)).put("sourceObjectId", "C7");
        PacketBuilder builder = new PacketBuilder(kb, dir.resolve("X-1_enriched.json"),
                dir.resolve("Rule_Catalog.json"), dir.resolve("cards.md"), MAPPER);
        return builder.chunks("X-1", new RunView("r1", "X-1", "b1", 5L, "CONFIRMED", run))
                .get(0).packet().path("items").get(0).path("locationParameters").get(0).path("kbComments");
    }

    @Test
    void theParentsCommentOnACellComesFromTheKbDatabase() throws Exception {
        sql(comment(1, "b1", 5, "Use the partner name", "\"cell_id\":\"C7\""));

        JsonNode comments = commentsOfTheValueSource();

        assertEquals(1, comments.size());
        assertEquals("Use the partner name", comments.get(0).path("text").asText());
        assertEquals("INSTRUCTION", comments.get(0).path("type").asText());
    }

    @Test
    void aCommentOfAnotherDocumentOrBuildNeverReachesThePacket() throws Exception {
        sql(comment(1, "b1", 6, "Same form code, other title", "\"cell_id\":\"C7\""),
                comment(2, "b0", 5, "Other build", "\"cell_id\":\"C7\""),
                comment(3, "b1", 5, "Own comment of the parent", "\"cell_id\":\"C7\""));

        JsonNode comments = commentsOfTheValueSource();

        assertEquals(1, comments.size());
        assertEquals("Own comment of the parent", comments.get(0).path("text").asText());
    }

    @Test
    void aCommentOnTheRowOfTheCellAlsoReachesTheCell() throws Exception {
        sql("INSERT INTO ref_document_object VALUES (20, 'b1', 5, NULL, 'R2', NULL, 'table_row', 'CANONICAL', 20, 1, 2, NULL, NULL, NULL)",
                "UPDATE ref_document_object SET parent_object_pk=20 WHERE build_id='b1' AND object_pk=7",
                comment(1, "b1", 5, "About the whole row", "\"row_id\":\"R2\""));

        JsonNode comments = commentsOfTheValueSource();

        assertEquals(1, comments.size());
        assertEquals("About the whole row", comments.get(0).path("text").asText());
    }

    @Test
    void aDocumentWithoutCommentsGivesAnEmptyList() throws Exception {
        assertEquals(0, commentsOfTheValueSource().size());
    }
}
