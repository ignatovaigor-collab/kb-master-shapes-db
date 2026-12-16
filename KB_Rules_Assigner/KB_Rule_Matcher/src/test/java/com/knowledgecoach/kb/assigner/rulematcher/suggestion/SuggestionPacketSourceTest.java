package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RuleIndex;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuggestionPacketSourceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ENRICHED = """
            {"document": {"id": "X-1"},
             "html_objects": [
               {"id": "t1", "tag": "TABLE", "document_order": 1, "attributes": {"data-table-update": ""}},
               {"id": "r11", "tag": "TR", "parent_id": "t1", "document_order": 2, "attributes": {"data-row-type": "header"}},
               {"id": "c111", "tag": "TD", "parent_id": "r11", "document_order": 3},
               {"id": "x111", "tag": "SPAN", "parent_id": "c111", "document_order": 4, "node_value": "Question"},
               {"id": "t2", "tag": "TABLE", "document_order": 5},
               {"id": "r21", "tag": "TR", "parent_id": "t2", "document_order": 6},
               {"id": "c211", "tag": "TD", "parent_id": "r21", "document_order": 7},
               {"id": "x211", "tag": "SPAN", "parent_id": "c211", "document_order": 8, "node_value": "Partner"}
             ]}""";
    private static final String CATALOG = """
            {"rules": [{"ruleId": "R1", "humanReadableName": "Sign off", "descriptionText": "d", "parameterGroups": []},
                       {"ruleId": "R2", "humanReadableName": "Show", "descriptionText": "d", "parameterGroups": []}]}""";
    private static final String BLOCK = "Purpose: Do a thing.\n1. a\n2. b\n3. Use when asked.";

    private TargetFacts facts;
    private List<RuleIndex.Entry> offered;
    private Path dir;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        this.dir = dir;
        Files.writeString(dir.resolve("X-1_enriched.json"), ENRICHED);
        Files.writeString(dir.resolve("catalog.json"), CATALOG);
        String card = "## 1. Rule %s\n- **Rule ID:** `%s`\n- **Observed-pattern confidence:** **HIGH**\n\n### Tier 3 additional context\n\n```text\n"
                + BLOCK + "\n```\n\n";
        Files.writeString(dir.resolve("cards.md"), "# Cards\n\n## Per-rule context segments\n\n" + card.formatted("R1", "R1")
                + card.formatted("R2", "R2"));
        facts = TargetFacts.load(dir.resolve("X-1_enriched.json"), MAPPER);
        RuleIndex index = RuleIndex.load(MAPPER, dir.resolve("catalog.json"), dir.resolve("cards.md"));
        offered = index.offered(Set.of("HIGH"), Set.of());
    }

    private SuggestionPacketSource source(SuggestionConfig config, List<RuleIndex.Entry> rules) {
        SuggestionInput input = new SuggestionInput("X-1", new TreeMap<>(Map.of(1, Map.of("R1", 3))), Map.of("R1", "Sign off"));
        return new SuggestionPacketSource(facts, rules, input, config, MAPPER);
    }

    @Test
    void thePacketHoldsTheTablesFactsPlacedRulesAndEveryOfferedRule() throws Exception {
        List<PacketSource.Chunk> chunks = source(SuggestionConfig.DEFAULT, offered).chunks("X-1", null);
        assertEquals(1, chunks.size());
        assertEquals("X-1_sugg_chunk01", chunks.get(0).name());
        assertEquals(List.of("T1", "T2"), chunks.get(0).itemIds());
        JsonNode packet = chunks.get(0).packet();
        assertEquals(2, packet.path("document").path("targetTablesOverview").size());
        assertEquals("[\"Question\"]", packet.path("document").path("targetTablesOverview").get(0).path("headerRow").toString());
        assertEquals("customizable", packet.path("tableFacts").get(0).path("kind").asText());
        assertEquals("{\"1\":\"header\"}", packet.path("tableFacts").get(0).path("rowTypes").toString());
        assertEquals("standard", packet.path("tableFacts").get(1).path("kind").asText());
        assertEquals("[{\"T\":1,\"rules\":[{\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"count\":3}]}]", packet.path("alreadyPlaced").toString());
        assertEquals(2, packet.path("ruleIndex").size());
        assertEquals("R1", packet.path("ruleIndex").get(0).path("ruleId").asText());
        assertEquals("R2", packet.path("ruleIndex").get(1).path("ruleId").asText());
        assertEquals(0, packet.path("targetDocumentComments").size());
    }

    @Test
    void aChunkClosesAtTheTableLimitAndKeepsTheWholeOverview() throws Exception {
        List<PacketSource.Chunk> chunks = source(new SuggestionConfig(Set.of("HIGH"), 1, 120_000), offered).chunks("X-1", null);
        assertEquals(2, chunks.size());
        assertEquals(List.of("T1"), chunks.get(0).itemIds());
        assertEquals(List.of("T2"), chunks.get(1).itemIds());
        assertEquals("X-1_sugg_chunk02", chunks.get(1).name());
        assertEquals(1, chunks.get(1).packet().path("targetTables").size());
        assertEquals(2, chunks.get(1).packet().path("document").path("targetTablesOverview").size());
        assertEquals(0, chunks.get(1).packet().path("alreadyPlaced").size());
    }

    @Test
    void aPartnerOfAPlacedRuleIsListedAsCoveredOnThatTableOnly() throws Exception {
        Path file = dir.resolve("families.json");
        Files.writeString(file, "{\"pairs\":[{\"a\":\"R1\",\"b\":\"R2\",\"enabled\":true}]}");
        RuleFamilies families = RuleFamilies.load(MAPPER, file, Set.of("R1", "R2"));
        SuggestionInput input = new SuggestionInput("X-1", new TreeMap<>(Map.of(1, Map.of("R1", 3))), Map.of("R1", "Sign off"));
        JsonNode packet = new SuggestionPacketSource(facts, offered, input, SuggestionConfig.DEFAULT, MAPPER, families)
                .chunks("X-1", null).get(0).packet();
        assertEquals("[{\"T\":1,\"rules\":[{\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"count\":3},"
                + "{\"ruleId\":\"R2\",\"ruleName\":\"Show\",\"count\":0,\"coveredBy\":\"Sign off\"}]}]", packet.path("alreadyPlaced").toString());
        JsonNode plain = source(SuggestionConfig.DEFAULT, offered).chunks("X-1", null).get(0).packet();
        assertEquals(1, plain.path("alreadyPlaced").get(0).path("rules").size(), "without families nothing is covered");
    }

    @Test
    void withNoRuleToOfferThereAreNoChunks() {
        assertTrue(source(SuggestionConfig.DEFAULT, List.of()).chunks("X-1", null).isEmpty());
    }
}
