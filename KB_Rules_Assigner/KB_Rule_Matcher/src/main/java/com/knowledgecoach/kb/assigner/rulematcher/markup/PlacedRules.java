package com.knowledgecoach.kb.assigner.rulematcher.markup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: the applied placements of a consolidated result grouped by target table, with the KB cell each came from.
 * Place: joins the consolidated items with the pass 1 packets, the only place that holds a parameter's KB position.
 * Contract: only applied items; a pass 2 item takes the KB cells of its pass 1 example; the KB kind is a first guess.
 * Verification: PlacedRulesTest.
 */
public final class PlacedRules {

    /** The rules placed in one target table and, per KB table, how many parameters came from it. */
    public record ForTable(List<ObjectNode> rules, Map<Integer, Integer> kbTables) {}

    private static final Set<String> KINDS = Set.of("TEXT", "NUMBER", "DATE", "SELECT", "SIGNOFF", "TARGET");

    private PlacedRules() {}

    /** The KB control kind of a control type or an expected signature "type:...", or null when it has no kind of its own. */
    static String kindOf(String typeOrSignature) {
        if (typeOrSignature == null || typeOrSignature.isBlank()) return null;
        String type = typeOrSignature.contains(":") ? typeOrSignature.substring(0, typeOrSignature.indexOf(':')) : typeOrSignature;
        String kind = switch (type.trim().toLowerCase(Locale.ROOT)) {
            case "singleselect", "multiselect" -> "SELECT";
            default -> type.trim().toUpperCase(Locale.ROOT);
        };
        return KINDS.contains(kind) ? kind : null;
    }

    public static Map<Integer, ForTable> byTable(JsonNode items, List<JsonNode> pass1Packets, ObjectMapper mapper) {
        Map<String, JsonNode> locations = new HashMap<>();
        for (JsonNode packet : pass1Packets) {
            for (JsonNode item : packet.path("items")) {
                for (JsonNode location : item.path("locationParameters")) {
                    locations.put(item.path("itemId").asText() + "|" + location.path("key").asText(), location);
                }
            }
        }
        Map<Integer, ForTable> out = new TreeMap<>();
        for (JsonNode item : items) {
            if (!item.path("applied").asBoolean()) continue;
            String source = "EXTENSION".equals(item.path("pass").asText()) ? item.path("exampleItemId").asText("") : item.path("itemId").asText();
            Map<Integer, ObjectNode> ruleInTable = new HashMap<>();
            for (JsonNode placement : item.path("placements")) {
                if (!placement.path("T").isInt()) continue;
                int t = placement.path("T").asInt();
                ForTable table = out.computeIfAbsent(t, k -> new ForTable(new ArrayList<>(), new LinkedHashMap<>()));
                ObjectNode rule = ruleInTable.computeIfAbsent(t, k -> {
                    ObjectNode created = mapper.createObjectNode();
                    created.put("ruleName", item.path("ruleName").asText());
                    created.putArray("parameters");
                    table.rules().add(created);
                    return created;
                });
                JsonNode location = locations.get(source + "|" + placement.path("key").asText());
                ObjectNode parameter = ((ArrayNode) rule.get("parameters")).addObject();
                parameter.put("role", location == null ? "" : location.path("role").asText(""));
                if (placement.path("R").isInt()) parameter.put("R", placement.path("R").asInt());
                if (placement.path("C").isInt()) parameter.put("C", placement.path("C").asInt());
                JsonNode kbAt = location == null ? null : location.path("kbAt");
                if (kbAt != null && kbAt.path("T").isInt()) {
                    ObjectNode kb = parameter.putObject("kb");
                    kb.put("T", kbAt.path("T").asInt());
                    if (kbAt.path("R").isInt()) kb.put("R", kbAt.path("R").asInt());
                    if (kbAt.path("C").isInt()) kb.put("C", kbAt.path("C").asInt());
                    table.kbTables().merge(kbAt.path("T").asInt(), 1, Integer::sum);
                } else {
                    parameter.putNull("kb");
                }
                String kind = location == null ? null : location.path("kbControl").has("type")
                        ? kindOf(location.path("kbControl").path("type").asText()) : kindOf(location.path("kbExpectedControl").asText(null));
                if (kind == null) parameter.putNull("kbKind"); else parameter.put("kbKind", kind);
            }
        }
        return out;
    }
}
