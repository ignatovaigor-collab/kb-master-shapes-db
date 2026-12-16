package com.knowledgecoach.kb.assigner.rulematcher.markup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MarkupPacketSourceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    /** Table 1 has rows x 2 cells (row 1 typed header or not; row 2 column 1 holds a long text; column 2 is empty below row 1); table 2 is one typed header row. */
    private TargetFacts target(int rows) throws Exception {
        return target(rows, true);
    }

    private TargetFacts target(int rows, boolean typedHeader) throws Exception {
        StringBuilder b = new StringBuilder("{\"document\": {\"id\": \"X-1\"}, \"html_objects\": [{\"id\": \"t1\", \"tag\": \"TABLE\", \"document_order\": 1}");
        int order = 2;
        for (int r = 1; r <= rows; r++) {
            b.append(",{\"id\": \"r").append(r).append("\", \"tag\": \"TR\", \"parent_id\": \"t1\", \"document_order\": ").append(order++)
                    .append(r == 1 && typedHeader ? ", \"attributes\": {\"data-row-type\": \"header\"}}" : "}");
            for (int c = 1; c <= 2; c++) {
                String text = c == 2 && r > 1 ? "" : r == 2 ? "x".repeat(100) : "row " + r;
                b.append(",{\"id\": \"c").append(r).append(c).append("\", \"tag\": \"TD\", \"parent_id\": \"r").append(r)
                        .append("\", \"document_order\": ").append(order++).append("}");
                if (!text.isEmpty()) {
                    b.append(",{\"id\": \"s").append(r).append(c).append("\", \"tag\": \"SPAN\", \"parent_id\": \"c").append(r).append(c)
                            .append("\", \"document_order\": ").append(order++).append(", \"node_value\": \"").append(text).append("\"}");
                }
            }
        }
        b.append(",{\"id\": \"t2\", \"tag\": \"TABLE\", \"document_order\": ").append(order++).append("}")
                .append(",{\"id\": \"u1\", \"tag\": \"TR\", \"parent_id\": \"t2\", \"document_order\": ").append(order++)
                .append(", \"attributes\": {\"data-row-type\": \"header\"}}")
                .append(",{\"id\": \"v1\", \"tag\": \"TD\", \"parent_id\": \"u1\", \"document_order\": ").append(order).append("}")
                .append("]}");
        Path file = dir.resolve("X-1_enriched.json");
        Files.writeString(file, b.toString());
        return TargetFacts.load(file, MAPPER);
    }

    private static ObjectNode rule(String name, String parameters) throws Exception {
        return (ObjectNode) MAPPER.readTree("{\"ruleName\": \"" + name + "\", \"parameters\": " + parameters + "}");
    }

    private static final MarkupPacketSource.KbTables KB = kbT -> (ObjectNode) MAPPER.readTree(
            "{\"kbT\": " + kbT + ", \"rows\": [{\"R\": 2, \"level\": 0, \"cells\": [{\"C\": 2, \"control\": {\"kind\": \"NUMBER_CURRENCY\"}}]}]}");

    private static Map<Integer, PlacedRules.ForTable> placed(Map<Integer, Integer> kbTables, ObjectNode... rules) {
        Map<Integer, PlacedRules.ForTable> out = new LinkedHashMap<>();
        out.put(1, new PlacedRules.ForTable(new ArrayList<>(List.of(rules)), new LinkedHashMap<>(kbTables)));
        return out;
    }

    @Test
    void aWindowHoldsTheTargetRowsTheRulesInItTheKbTablesAndTheirCorrectedKinds() throws Exception {
        ObjectNode copy = rule("Copy Data", "[{\"role\": \"Target\", \"R\": 3, \"C\": 2, \"kb\": {\"T\": 4, \"R\": 2, \"C\": 2}, \"kbKind\": \"TEXT\"},"
                + " {\"role\": \"Source\", \"R\": 3, \"kb\": null, \"kbKind\": null}]");
        MarkupPacketSource source = new MarkupPacketSource(target(4), placed(Map.of(4, 1), copy), KB, MarkupConfig.DEFAULT);

        List<PacketSource.Chunk> chunks = source.chunks("X-1", null);

        assertEquals(1, chunks.size());
        PacketSource.Chunk chunk = chunks.get(0);
        assertEquals("X-1-T01-W1_mk", chunk.name());
        assertEquals(List.of("X-1-T01-W1"), chunk.itemIds());
        JsonNode packet = chunk.packet();
        assertEquals("{\"code\":\"X-1\",\"T\":1,\"windowId\":\"X-1-T01-W1\",\"judgeFromR\":2,\"judgeToR\":4,\"rowsInTable\":4}",
                packet.path("document").toString());
        assertEquals(4, packet.path("target").path("rows").size());
        assertEquals("{\"R\":1,\"cells\":[\"row 1\",\"row 1\"]}", packet.path("target").path("rows").get(0).toString());
        assertEquals("[{\"R\":1,\"type\":\"header\"}]", packet.path("target").path("rowMarkup").toString());
        assertEquals("{\"kind\":\"standard\"}", packet.path("tableMarkup").toString());
        JsonNode parameters = packet.path("placedRules").get(0).path("parameters");
        assertEquals("NUMBER_CURRENCY", parameters.get(0).path("kbKind").asText());
        assertTrue(parameters.get(1).path("kbKind").isNull());
        assertEquals(4, packet.path("kbTables").get(0).path("kbT").asInt());
        assertEquals(0, packet.path("targetDocumentComments").size());
    }

    @Test
    void aLongTableIsJudgedInWindowsAndEarlierRowsAreShortenedContext() throws Exception {
        ObjectNode copy = rule("Copy Data", "[{\"role\": \"Target\", \"R\": 2, \"C\": 2, \"kb\": null, \"kbKind\": null},"
                + " {\"role\": \"Target\", \"R\": 5, \"C\": 2, \"kb\": null, \"kbKind\": null}]");
        MarkupPacketSource source = new MarkupPacketSource(target(5), placed(Map.of(), copy), KB, MarkupConfig.DEFAULT.withJudgeRows(2));

        List<PacketSource.Chunk> chunks = source.chunks("X-1", null);

        assertEquals(2, chunks.size());
        JsonNode first = chunks.get(0).packet(), second = chunks.get(1).packet();
        assertEquals(2, first.path("document").path("judgeFromR").asInt());
        assertEquals(3, first.path("document").path("judgeToR").asInt());
        assertEquals(4, second.path("document").path("judgeFromR").asInt());
        assertEquals(5, second.path("document").path("judgeToR").asInt());
        assertEquals(100, first.path("target").path("rows").get(1).path("cells").get(0).asText().length());
        assertEquals(61, second.path("target").path("rows").get(1).path("cells").get(0).asText().length());
        assertEquals(1, first.path("placedRules").get(0).path("parameters").size());
        assertEquals(2, first.path("placedRules").get(0).path("parameters").get(0).path("R").asInt());
        assertEquals(5, second.path("placedRules").get(0).path("parameters").get(0).path("R").asInt());
    }

    @Test
    void onlyTheKbTablesMostUsedByTheRulesAreShownAndATableWithoutRowsToJudgeIsReported() throws Exception {
        ObjectNode copy = rule("Copy Data", "[]");
        Map<Integer, PlacedRules.ForTable> placed = placed(Map.of(4, 1, 5, 3, 6, 2), copy);
        placed.put(2, new PlacedRules.ForTable(new ArrayList<>(), new LinkedHashMap<>()));
        placed.put(9, new PlacedRules.ForTable(new ArrayList<>(), new LinkedHashMap<>()));
        MarkupPacketSource source = new MarkupPacketSource(target(3), placed, KB, new MarkupConfig(80, 2));

        List<PacketSource.Chunk> chunks = source.chunks("X-1", null);

        assertEquals(1, chunks.size());
        JsonNode kbTables = chunks.get(0).packet().path("kbTables");
        assertEquals(2, kbTables.size());
        assertEquals(5, kbTables.get(0).path("kbT").asInt());
        assertEquals(6, kbTables.get(1).path("kbT").asInt());
        assertEquals(0, chunks.get(0).packet().path("placedRules").size());
        assertEquals(List.of(2, 9), source.skippedTables());
    }

    @Test
    void theGuessedKindStaysForAKbRowNotShownAndIsDroppedForAShownCellWithoutAControlAndTiesGoToTheLowerKbTable() throws Exception {
        ObjectNode copy = rule("Copy Data", "[{\"role\": \"Target\", \"R\": 3, \"C\": 2, \"kb\": {\"T\": 4, \"R\": 9, \"C\": 9}, \"kbKind\": \"TEXT\"},"
                + " {\"role\": \"Source\", \"R\": 3, \"kb\": {\"T\": 4, \"R\": 2, \"C\": 1}, \"kbKind\": \"TEXT\"}]");
        MarkupPacketSource source = new MarkupPacketSource(target(4), placed(Map.of(6, 2, 5, 2, 4, 2), copy), KB, new MarkupConfig(80, 2));

        JsonNode packet = source.chunks("X-1", null).get(0).packet();

        assertEquals("TEXT", packet.path("placedRules").get(0).path("parameters").get(0).path("kbKind").asText());
        assertTrue(packet.path("placedRules").get(0).path("parameters").get(1).path("kbKind").isNull(), "the KB row is shown and its cell has no control");
        assertEquals(List.of(4, 5), List.of(packet.path("kbTables").get(0).path("kbT").asInt(), packet.path("kbTables").get(1).path("kbT").asInt()));
    }

    @Test
    void aRowOneThatIsNotTypedHeaderIsJudgedLikeAnyOtherRow() throws Exception {
        ObjectNode copy = rule("Copy Data", "[]");

        JsonNode packet = new MarkupPacketSource(target(3, false), placed(Map.of(), copy), KB, MarkupConfig.DEFAULT).chunks("X-1", null).get(0).packet();

        assertEquals(1, packet.path("document").path("judgeFromR").asInt());
        assertEquals(3, packet.path("document").path("judgeToR").asInt());
        assertEquals(0, packet.path("target").path("rowMarkup").size());
    }

    @Test
    void aTableOfOneUntypedRowIsJudgedButOneTypedHeaderRowIsReportedAsNothingToJudge() throws Exception {
        ObjectNode copy = rule("Copy Data", "[]");
        Map<Integer, PlacedRules.ForTable> placed = placed(Map.of(), copy);
        placed.put(2, new PlacedRules.ForTable(new ArrayList<>(), new LinkedHashMap<>()));

        MarkupPacketSource single = new MarkupPacketSource(target(1, false), placed(Map.of(), copy), KB, MarkupConfig.DEFAULT);
        MarkupPacketSource typed = new MarkupPacketSource(target(1, true), placed, KB, MarkupConfig.DEFAULT);

        assertEquals(1, single.chunks("X-1", null).size());
        assertEquals(1, single.chunks("X-1", null).get(0).packet().path("document").path("judgeToR").asInt());
        assertEquals(List.of(1, 2), typed.skippedTables());
        assertEquals(0, typed.chunks("X-1", null).size());
    }

    @Test
    void aWindowEndsExactlyAtTheLimitAndTheNextRowStartsAnotherWindow() throws Exception {
        ObjectNode copy = rule("Copy Data", "[]");

        List<PacketSource.Chunk> exact = new MarkupPacketSource(target(5), placed(Map.of(), copy), KB, MarkupConfig.DEFAULT.withJudgeRows(4)).chunks("X-1", null);
        List<PacketSource.Chunk> over = new MarkupPacketSource(target(6), placed(Map.of(), copy), KB, MarkupConfig.DEFAULT.withJudgeRows(4)).chunks("X-1", null);

        assertEquals(1, exact.size());
        assertEquals(5, exact.get(0).packet().path("document").path("judgeToR").asInt());
        assertEquals(2, over.size());
        assertEquals(6, over.get(1).packet().path("document").path("judgeFromR").asInt());
        assertEquals(6, over.get(1).packet().path("document").path("judgeToR").asInt());
    }
}
