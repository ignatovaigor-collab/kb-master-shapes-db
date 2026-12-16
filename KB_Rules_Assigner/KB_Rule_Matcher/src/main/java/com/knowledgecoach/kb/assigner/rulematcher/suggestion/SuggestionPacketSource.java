package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.packet.PacketSource;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RuleIndex;
import com.knowledgecoach.kb.assigner.rulematcher.packet.RunView;
import com.knowledgecoach.kb.assigner.rulematcher.packet.TargetFacts;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: builds the suggestion packets: the target's tables in chunks, each with facts, comments and the rule index.
 * Place: new in pass 3; the unit to decide is a table, named T<number>, so the runner's splitting works as it is.
 * Contract: all offered rules go in each packet; placed rules and their covered partners are listed per table.
 * Verification: SuggestionPacketSourceTest.
 */
public final class SuggestionPacketSource implements PacketSource {

    private final TargetFacts facts;
    private final List<RuleIndex.Entry> offered;
    private final SuggestionInput input;
    private final SuggestionConfig config;
    private final ObjectMapper mapper;
    private final RuleFamilies families;
    private final Map<String, String> offeredNames = new HashMap<>();

    public SuggestionPacketSource(TargetFacts facts, List<RuleIndex.Entry> offered, SuggestionInput input, SuggestionConfig config,
            ObjectMapper mapper) {
        this(facts, offered, input, config, mapper, RuleFamilies.none());
    }

    public SuggestionPacketSource(TargetFacts facts, List<RuleIndex.Entry> offered, SuggestionInput input, SuggestionConfig config,
            ObjectMapper mapper, RuleFamilies families) {
        this.facts = facts;
        this.offered = offered;
        this.input = input;
        this.config = config;
        this.mapper = mapper;
        this.families = families;
        for (RuleIndex.Entry e : offered) offeredNames.put(e.ruleId(), e.name());
    }

    @Override
    public List<Chunk> chunks(String targetCode, RunView run) {
        List<Chunk> chunks = new ArrayList<>();
        if (offered.isEmpty()) return chunks;
        List<Integer> current = new ArrayList<>();
        for (int t = 1; t <= facts.tableCount(); t++) {
            current.add(t);
            if (current.size() > 1 && (current.size() > config.maxTables()
                    || packet(targetCode, current).toString().length() > config.maxChars())) {
                current.remove(current.size() - 1);
                chunks.add(chunk(targetCode, chunks.size() + 1, current));
                current = new ArrayList<>(List.of(t));
            }
        }
        if (!current.isEmpty()) chunks.add(chunk(targetCode, chunks.size() + 1, current));
        return chunks;
    }

    private Chunk chunk(String code, int number, List<Integer> tables) {
        return new Chunk(String.format("%s_sugg_chunk%02d", code, number), packet(code, tables));
    }

    ObjectNode packet(String code, List<Integer> tables) {
        ObjectNode packet = mapper.createObjectNode();
        ObjectNode document = packet.putObject("document");
        document.put("code", code);
        ArrayNode overview = document.putArray("targetTablesOverview");
        for (int t = 1; t <= facts.tableCount(); t++) {
            List<List<String>> rows = facts.rows(t);
            ObjectNode o = overview.addObject();
            o.put("T", t);
            o.put("rows", rows.size());
            o.put("cols", rows.stream().mapToInt(List::size).max().orElse(0));
            ArrayNode header = o.putArray("headerRow");
            if (!rows.isEmpty()) rows.get(0).forEach(header::add);
        }
        ArrayNode targetTables = packet.putArray("targetTables");
        ArrayNode tableFacts = packet.putArray("tableFacts");
        ArrayNode alreadyPlaced = packet.putArray("alreadyPlaced");
        ArrayNode candidates = packet.putArray("candidates");
        for (int t : tables) {
            ObjectNode table = targetTables.addObject();
            table.put("T", t);
            ArrayNode rows = table.putArray("rows");
            for (List<String> row : facts.rows(t)) {
                ArrayNode cells = rows.addArray();
                row.forEach(cells::add);
            }
            ObjectNode fact = tableFacts.addObject();
            fact.put("T", t);
            fact.put("kind", facts.kind(t));
            ObjectNode rowTypes = fact.putObject("rowTypes");
            facts.rowTypes(t).forEach((row, type) -> rowTypes.put(String.valueOf(row), type));
            Map<String, Integer> placed = input.placedOn(t);
            if (!placed.isEmpty()) {
                ObjectNode entry = alreadyPlaced.addObject();
                entry.put("T", t);
                ArrayNode rules = entry.putArray("rules");
                placed.forEach((ruleId, count) -> rules.addObject().put("ruleId", ruleId).put("ruleName", input.nameOf(ruleId)).put("count", count));
                coveredPartners(placed).forEach((ruleId, by) ->
                        rules.addObject().put("ruleId", ruleId).put("ruleName", offeredNames.get(ruleId)).put("count", 0).put("coveredBy", by));
            }
            ObjectNode candidate = candidates.addObject();
            candidate.put("candId", "T" + t);
            candidate.put("T", t);
        }
        packet.set("targetDocumentComments", facts.comments());
        packet.set("ruleIndex", RuleIndex.toJson(mapper, offered));
        return packet;
    }

    /** Offered rules that do the same job as a rule placed on the table, with the name of the placed rule that covers them. */
    private Map<String, String> coveredPartners(Map<String, Integer> placed) {
        Map<String, String> covered = new LinkedHashMap<>();
        for (String placedId : placed.keySet()) {
            for (String partner : families.partnersOf(placedId)) {
                if (!placed.containsKey(partner) && offeredNames.containsKey(partner)) covered.putIfAbsent(partner, input.nameOf(placedId));
            }
        }
        return covered;
    }
}
