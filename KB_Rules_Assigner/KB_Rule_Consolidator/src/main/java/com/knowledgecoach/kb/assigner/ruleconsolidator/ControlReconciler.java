package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Purpose: the input controls the applied placements need on the target, from the KB controls of their source cells.
 * Place: used by Consolidator after the items are merged; the matcher's markup pass reads the placements itself.
 * Contract: a review list only (the export writes markup entries); one entry per cell, CONFLICT if kinds differ.
 * Verification: ControlReconcilerTest and ConsolidatorTest.
 */
final class ControlReconciler {

    private record Cell(int table, int row, int cell) {}

    private static final class Entry {
        final Set<String> kinds = new LinkedHashSet<>();
        final Set<String> kbTypes = new LinkedHashSet<>();
        final List<ObjectNode> sources = new ArrayList<>();
        boolean multiple;
    }

    private final ObjectMapper mapper;

    ControlReconciler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** The KB's control type of a parameter as the packet shows it: the control itself, or the expected signature "type:...". */
    static String kbTypeOf(JsonNode location) {
        String type = location.path("kbControl").path("type").asText("");
        if (type.isEmpty()) {
            String signature = location.path("kbExpectedControl").asText("");
            type = signature.contains(":") ? signature.substring(0, signature.indexOf(':')) : signature;
        }
        return type.isBlank() ? null : type.trim();
    }

    /** The control kind of the CMS vocabulary for a KB control type; a type with no kind of its own keeps its name in capitals. */
    static String kindOf(String kbType) {
        return switch (kbType.toLowerCase(Locale.ROOT)) {
            case "text" -> "TEXT";
            case "number" -> "NUMBER";
            case "date" -> "DATE";
            case "singleselect", "multiselect" -> "SELECT";
            case "signoff" -> "SIGNOFF";
            case "target" -> "TARGET";
            default -> kbType.toUpperCase(Locale.ROOT);
        };
    }

    /**
     * Entries by table, row and cell. A pass 2 item takes the control from the pass 1 item it copied its placements from,
     * because it has no KB source of its own; a placement that is not a whole cell, or has no KB control, gives no entry.
     */
    ArrayNode reconcile(ArrayNode items, Map<String, List<JsonNode>> parameters) {
        Map<Cell, Entry> entries = new TreeMap<>(Comparator.comparingInt(Cell::table).thenComparingInt(Cell::row).thenComparingInt(Cell::cell));
        for (JsonNode item : items) {
            if (!item.path("applied").asBoolean()) continue;
            String sourceItem = "EXTENSION".equals(item.path("pass").asText()) ? item.path("exampleItemId").asText("") : item.path("itemId").asText();
            List<JsonNode> locations = parameters.getOrDefault(sourceItem, List.of());
            for (JsonNode placement : item.path("placements")) {
                if (!placement.path("T").isInt() || !placement.path("R").isInt() || !placement.path("C").isInt()) continue;
                String key = placement.path("key").asText();
                String kbType = null;
                for (JsonNode location : locations) {
                    if (key.equals(location.path("key").asText())) {
                        kbType = kbTypeOf(location);
                        break;
                    }
                }
                if (kbType == null || "hidden".equalsIgnoreCase(kbType)) continue;
                Entry entry = entries.computeIfAbsent(new Cell(placement.path("T").asInt(), placement.path("R").asInt(),
                        placement.path("C").asInt()), c -> new Entry());
                entry.kinds.add(kindOf(kbType));
                entry.multiple |= "multiselect".equalsIgnoreCase(kbType);
                entry.kbTypes.add(kbType);
                ObjectNode source = mapper.createObjectNode();
                source.put("itemId", item.path("itemId").asText());
                source.set("ruleId", item.path("ruleId"));
                source.put("key", key);
                for (JsonNode location : locations) {
                    if (key.equals(location.path("key").asText())) source.put("role", location.path("role").asText());
                }
                entry.sources.add(source);
            }
        }
        ArrayNode out = mapper.createArrayNode();
        entries.forEach((cell, entry) -> {
            ObjectNode o = out.addObject();
            o.put("T", cell.table());
            o.put("R", cell.row());
            o.put("C", cell.cell());
            boolean conflict = entry.kinds.size() > 1;
            if (conflict) o.putNull("kind"); else o.put("kind", entry.kinds.iterator().next());
            o.put("multiple", entry.multiple);
            ArrayNode kbTypes = o.putArray("kbTypes");
            entry.kbTypes.forEach(kbTypes::add);
            o.put("status", conflict ? "CONFLICT" : "REQUIRED");
            ArrayNode sources = o.putArray("sources");
            entry.sources.forEach(sources::add);
        });
        return out;
    }
}
