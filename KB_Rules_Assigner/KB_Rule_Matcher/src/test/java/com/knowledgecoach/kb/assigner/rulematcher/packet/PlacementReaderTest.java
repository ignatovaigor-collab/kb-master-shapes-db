package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlacementReaderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private RunDatabase database;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        database = RunDatabase.open(dir.resolve("runs.db"));
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{\"parentDecisionMode\":\"CONFIRMED\"}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r2','b1','COMPLETED_WITH_ERRORS','{}','2026-01-01')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,parent_document_id,status)"
                    + " VALUES (1,'r1','b1','X-1',5,'SUCCEEDED')");
            s.executeUpdate("INSERT INTO run_document(run_document_id,inheritance_run_id,reference_build_id,document_code,status)"
                    + " VALUES (2,'r2','b1','X-1','FAILED')");
            s.executeUpdate("INSERT INTO run_rule_proposal(proposal_pk,inheritance_run_id,reference_build_id,run_document_id,rule_id,"
                    + "placement_method,decision,source_rule_instance_id,provenance_json,raw_proposal_json)"
                    + " VALUES (10,'r1','b1',1,'R1','DIRECT_LINEAGE','HUMAN_REVIEW','RI-1','{}','{\"ruleName\":\"Rule one\"}')");
            s.executeUpdate("INSERT INTO run_rule_proposal(proposal_pk,inheritance_run_id,reference_build_id,run_document_id,rule_id,"
                    + "placement_method,decision,provenance_json,raw_proposal_json)"
                    + " VALUES (11,'r1','b1',1,'R2','DIRECT_LINEAGE','ABSTAIN','{\"source_rule_instance\":\"RI-2\"}','{}')");
            s.executeUpdate("INSERT INTO run_parameter_mapping(inheritance_run_id,reference_build_id,run_document_id,proposal_pk,group_position,"
                    + "parameter_position,parameter_role,mapping_method,status,source_object_pk,evidence_json) VALUES ('r1','b1',1,10,1,1,'Value Source','PRESERVE_EXTERNAL_REFERENCE','MAPPED',22,"
                    + "'{\"sourceGroupPk\":3,\"repetitionIndex\":2,\"details\":{\"sourceCanonicalId\":\"C22\",\"sourceTableOrdinal\":1,\"repetitionIndex\":2}}')");
            s.executeUpdate("INSERT INTO run_parameter_mapping(inheritance_run_id,reference_build_id,run_document_id,proposal_pk,group_position,"
                    + "parameter_position,parameter_role,mapping_method,status,evidence_json) VALUES ('r1','b1',1,11,1,1,'Mystery','M','MAPPED',"
                    + "'{\"recipeKey\":\"k\"}')");
        }
    }

    @Test
    void thePlacementsKeepTheirOrderAndCarryTheParameterEvidence() throws Exception {
        RunView view;
        try (Connection c = database.connect()) {
            view = new PlacementReader(MAPPER).read(c, "r1");
        }
        assertEquals("X-1", view.targetCode());
        assertEquals("b1", view.buildId());
        assertEquals(5L, view.parentDocumentId());
        assertEquals("CONFIRMED", view.sourceMode());
        JsonNode placements = view.json().path("placements");
        assertEquals(2, placements.size());
        assertEquals("R1", placements.get(0).path("ruleId").asText());
        assertEquals("Rule one", placements.get(0).path("ruleName").asText());
        JsonNode parameter = placements.get(0).path("parameters").get(0);
        assertEquals("SOURCE", parameter.path("roleKind").asText());
        assertEquals("C22", parameter.path("sourceObjectId").asText());
        assertEquals(2, parameter.path("repetitionIndex").asInt());
        assertEquals("PRESERVE_EXTERNAL_REFERENCE", parameter.path("mappingMethod").asText());
        assertEquals(22L, parameter.path("sourceObjectPk").asLong());
        assertTrue(placements.get(1).path("parameters").get(0).path("sourceObjectPk").isNull());
        assertEquals(1, parameter.path("alignmentEvidence").path("sourceTableOrdinal").asInt());
        // the second rule has no ruleName in its raw JSON, so the rule id stands in; its source comes from the provenance
        assertEquals("R2", placements.get(1).path("ruleName").asText());
        assertEquals("UNKNOWN", placements.get(1).path("parameters").get(0).path("roleKind").asText());
        assertTrue(placements.get(1).path("parameters").get(0).path("alignmentEvidence").has("recipeKey"));
        assertEquals(Map.of("X-1-001", "RI-1", "X-1-002", "RI-2"), view.itemSources());
    }

    @Test
    void aRunThatDidNotSucceedOrDoesNotExistIsRefused() throws Exception {
        try (Connection c = database.connect()) {
            PlacementReader reader = new PlacementReader(MAPPER);
            assertThrows(IllegalStateException.class, () -> reader.read(c, "r2"));
            assertThrows(IllegalArgumentException.class, () -> reader.read(c, "nope"));
        }
    }
}
