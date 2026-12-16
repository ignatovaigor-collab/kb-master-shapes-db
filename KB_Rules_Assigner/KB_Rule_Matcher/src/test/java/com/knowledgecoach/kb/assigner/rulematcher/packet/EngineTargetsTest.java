package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineTargetsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Enriched objects point at HTML nodes through their CMS id, the way the real enriched file does. */
    private static final String TARGET = """
            {"document": {"id": "X-1"},
             "objects": [
               {"id": "table_1", "html_enrichment": {"cms_id": "cms-t1"}},
               {"id": "row_1", "html_enrichment": {"cms_id": "cms-r1"}},
               {"id": "cell_12", "html_enrichment": {"cms_id": "cms-c12"}},
               {"id": "cell_22", "html_enrichment": {"cms_id": "cms-c22"}},
               {"id": "cell_hidden", "html_enrichment": {"cms_id": "cms-none"}}
             ],
             "html_objects": [
               {"id": "h1", "tag": "TABLE", "document_order": 1, "attributes": {"id": "cms-t1"}},
               {"id": "hr1", "tag": "TR", "parent_id": "h1", "document_order": 2, "attributes": {"id": "cms-r1"}},
               {"id": "hc11", "tag": "TD", "parent_id": "hr1", "document_order": 3},
               {"id": "hc12", "tag": "TD", "parent_id": "hr1", "document_order": 4, "attributes": {"id": "cms-c12"}},
               {"id": "hr2", "tag": "TR", "parent_id": "h1", "document_order": 5},
               {"id": "hc21", "tag": "TD", "parent_id": "hr2", "document_order": 6},
               {"id": "hc22", "tag": "TD", "parent_id": "hr2", "document_order": 7, "attributes": {"id": "cms-c22"}}
             ]}""";

    private RunDatabase database;
    private Path target;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        target = Files.writeString(dir.resolve("X-1_enriched.json"), TARGET);
        database = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
            proposal(s, 10, "R1");
            proposal(s, 11, "R2");
            mapping(s, 10, 1, 0, "Target", "cell_22", 2);
            mapping(s, 10, 1, 1, "Reference", "row_1", 0);
            mapping(s, 10, 1, 2, "Other", "cell_hidden", 0);
            mapping(s, 10, 1, 3, "Unmapped", null, 0);
            mapping(s, 11, 1, 0, "Table", "table_1", 1);
        }
    }

    private static void proposal(Statement s, int pk, String rule) throws Exception {
        s.executeUpdate("INSERT INTO run_rule_proposal(proposal_pk,inheritance_run_id,reference_build_id,run_document_id,rule_id,"
                + "placement_method,decision,provenance_json,raw_proposal_json) VALUES (" + pk + ",'r1','b1',1,'" + rule
                + "','DIRECT_LINEAGE','HUMAN_REVIEW','{}','{}')");
    }

    private static void mapping(Statement s, int proposal, int group, int position, String role, String object, int repetition) throws Exception {
        s.executeUpdate("INSERT INTO run_parameter_mapping(inheritance_run_id,reference_build_id,run_document_id,proposal_pk,group_position,"
                + "parameter_position,parameter_role,target_object_id,mapping_method,status,evidence_json) VALUES ('r1','b1',1," + proposal + ","
                + group + "," + position + ",'" + role + "'," + (object == null ? "NULL" : "'" + object + "'")
                + ",'M','MAPPED','{\"details\":{\"repetitionIndex\":" + repetition + "}}')");
    }

    @Test
    void eachMappedParameterGetsItsVisibleTableRowAndCellUnderTheKeyOfThePackets() throws Exception {
        Map<String, ArrayNode> engine;
        try (Connection c = database.connect()) {
            engine = EngineTargets.read(c, "r1", target, MAPPER);
        }

        assertEquals(java.util.List.of("X-1-001", "X-1-002"), java.util.List.copyOf(engine.keySet()));
        ArrayNode first = engine.get("X-1-001");
        assertEquals(2, first.size(), "a hidden object and an unmapped parameter are not listed");
        JsonNode cell = first.get(0);
        assertEquals("g1.p0.r2", cell.path("key").asText());
        assertEquals("Target", cell.path("role").asText());
        assertEquals(1, cell.path("T").asInt());
        assertEquals(2, cell.path("R").asInt());
        assertEquals(2, cell.path("C").asInt());
        JsonNode row = first.get(1);
        assertEquals("g1.p1.r0", row.path("key").asText());
        assertEquals(1, row.path("R").asInt());
        assertTrue(row.path("C").isNull(), "a row has no cell");
        JsonNode table = engine.get("X-1-002").get(0);
        assertEquals(1, table.path("T").asInt());
        assertTrue(table.path("R").isNull() && table.path("C").isNull());
        assertNull(first.get(0).get("kbAt"));
    }
}
