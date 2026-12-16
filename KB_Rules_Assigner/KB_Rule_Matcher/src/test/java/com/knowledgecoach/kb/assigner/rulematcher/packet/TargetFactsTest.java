package com.knowledgecoach.kb.assigner.rulematcher.packet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TargetFactsTest {

    private static final String ENRICHED = """
            {"document": {"id": "X-1"},
             "html_objects": [
               {"id": "t1", "tag": "TABLE", "document_order": 1, "attributes": {"data-table-update": ""}},
               {"id": "r11", "tag": "TR", "parent_id": "t1", "document_order": 2, "attributes": {"data-row-type": "header"}},
               {"id": "c111", "tag": "TD", "parent_id": "r11", "document_order": 3},
               {"id": "x111", "tag": "SPAN", "parent_id": "c111", "document_order": 4, "node_value": "Question"},
               {"id": "r12", "tag": "TR", "parent_id": "t1", "document_order": 5},
               {"id": "c121", "tag": "TD", "parent_id": "r12", "document_order": 6},
               {"id": "r13", "tag": "TR", "parent_id": "t1", "document_order": 7, "attributes": {"data-row-type": "answer"}},
               {"id": "c131", "tag": "TD", "parent_id": "r13", "document_order": 8},
               {"id": "t2", "tag": "TABLE", "document_order": 9, "attributes": {"class": "wk-table"}},
               {"id": "r21", "tag": "TR", "parent_id": "t2", "document_order": 10},
               {"id": "c211", "tag": "TD", "parent_id": "r21", "document_order": 11},
               {"id": "x211", "tag": "SPAN", "parent_id": "c211", "document_order": 12, "node_value": "Partner"}
             ]}""";

    @TempDir
    Path dir;

    @Test
    void aTableIsCustomizableWhenItIsUpdateEnabledAndRowTypesFollowTheVisibleRowNumbers() throws Exception {
        Files.writeString(dir.resolve("X-1_enriched.json"), ENRICHED);
        TargetFacts facts = TargetFacts.load(dir.resolve("X-1_enriched.json"), new ObjectMapper());
        assertEquals(2, facts.tableCount());
        assertEquals(TargetFacts.CUSTOMIZABLE, facts.kind(1));
        assertEquals(TargetFacts.STANDARD, facts.kind(2));
        assertEquals(Map.of(1, "header", 3, "answer"), facts.rowTypes(1));
        assertEquals(Map.of(), facts.rowTypes(2));
        assertEquals(3, facts.rows(1).size());
        assertEquals("Question", facts.rows(1).get(0).get(0));
        assertEquals("", facts.rows(1).get(1).get(0));
        assertEquals("Partner", facts.rows(2).get(0).get(0));
        assertTrue(facts.comments().isEmpty());
    }
}
