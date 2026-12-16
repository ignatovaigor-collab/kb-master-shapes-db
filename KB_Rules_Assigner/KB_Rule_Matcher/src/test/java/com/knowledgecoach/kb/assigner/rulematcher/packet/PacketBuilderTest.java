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
