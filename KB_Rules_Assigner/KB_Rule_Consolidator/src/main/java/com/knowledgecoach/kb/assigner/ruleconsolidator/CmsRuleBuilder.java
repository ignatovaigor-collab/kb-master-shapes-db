package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Purpose: turns one KB rule instance (its rules-script JSON) into the same rule for a target document.
 * Place: the Studio's KcCmsRuleBuilder; only objectId and landlord references change, so the script schema is kept.
 * Contract: unresolved (or a column without a col id) gets NIL_UUID; a reference into another form is kept.
 * Verification: CmsExporterTest.
 */
public final class CmsRuleBuilder {
    public static final String NIL_UUID = "00000000-0000-0000-0000-000000000000";
    private static final Set<String> REFERENCE_TYPES =
            Set.of("tableCell", "tableRow", "table", "entityRow", "tableColumn", "section", "riskRow");

    /** Where the judgement put one rule parameter, by 1-based table, row and cell ordinal. */
    public record Place(Integer table, Integer row, Integer cell) {}

    /** What a build changed or could not resolve; filled across every rule of one export. */
    public static final class Stats {
        public int placeholders;
        public int rulesWithPlaceholders;
        public int keptKcFormReferences;
        public int keptForeignFormReferences;
        public int keptForeignObjectReferences;
        public int resolvedForeignObjectReferences;
        public final Map<String, Integer> placeholderByRole = new LinkedHashMap<>();
        public final Map<String, Integer> foreignObjectByRole = new LinkedHashMap<>();
        public final Map<String, Integer> resolvedForeignByRole = new LinkedHashMap<>();
        void placeholder(String role) { placeholders++; placeholderByRole.merge(role, 1, Integer::sum); }
        void foreignObject(String role) { keptForeignObjectReferences++; foreignObjectByRole.merge(role, 1, Integer::sum); }
        void resolvedForeign(String role) { resolvedForeignObjectReferences++; resolvedForeignByRole.merge(role, 1, Integer::sum); }
    }

    /** Parameter key as the judgement writes it ("g1.p0.r0") reduced to "group.position". */
    public static String positionOf(String key) {
        String[] parts = key.split("\\.");
        if (parts.length < 2 || !parts[0].startsWith("g") || !parts[1].startsWith("p")) return key;
        return parts[0].substring(1) + "." + parts[1].substring(1);
    }

    public ObjectNode build(JsonNode kbRule, Map<String, Place> placed, TargetHtmlIds ids, String targetLandlord,
            String kbLandlord, String ruleInstanceId, Stats stats) {
        return build(kbRule, placed, ids, targetLandlord, kbLandlord, ruleInstanceId, stats, ForeignLinks.NONE);
    }

    public ObjectNode build(JsonNode kbRule, Map<String, Place> placed, TargetHtmlIds ids, String targetLandlord,
            String kbLandlord, String ruleInstanceId, Stats stats, ForeignLinks foreign) {
        ObjectNode rule = kbRule.deepCopy();
        rule.put("ruleInstanceId", ruleInstanceId);
        String targetUuid = uuidOf(targetLandlord);
        int before = stats.placeholders;
        JsonNode groups = rule.path("parameterGroups");
        for (int gi = 0; gi < groups.size(); gi++) {
            JsonNode parameters = groups.get(gi).path("parameters");
            for (int pi = 0; pi < parameters.size(); pi++) {
                JsonNode parameter = parameters.get(pi);
                if (!(parameter.path("providedValue") instanceof ObjectNode value)) continue;
                String type = value.path("objectType").asText("");
                String role = parameter.path("parameterName").asText("parameter");
                if (REFERENCE_TYPES.contains(type)) {
                    if (intoAnotherForm(value, kbLandlord)) {
                        if (foreign.rewrite(value, type)) stats.resolvedForeign(role); else stats.foreignObject(role);
                        continue;
                    }
                    String id = resolve(type, placed.get(gi + "." + pi), ids);
                    value.put("objectId", id == null ? NIL_UUID : id);
                    value.put("landlord", targetLandlord);
                    if (id == null) stats.placeholder(role);
                } else if ("targetForm".equals(type)) {
                    if (Objects.equals(value.path("landlord").asText(null), kbLandlord)) {
                        value.put("objectId", targetUuid);
                        value.put("landlord", targetLandlord);
                        if (!value.path("friendlyId").asText("").isEmpty()) value.put("friendlyId", targetUuid);
                    } else stats.keptForeignFormReferences++;
                } else if ("kcForm".equals(type)) {
                    stats.keptKcFormReferences++;
                } else if (value.has("landlord") && Objects.equals(value.path("landlord").asText(null), kbLandlord)) {
                    value.put("landlord", targetLandlord);
                }
            }
        }
        if (stats.placeholders > before) stats.rulesWithPlaceholders++;
        return rule;
    }

    /** A reference whose landlord is another form than the KB source document; a missing or nil landlord is not. */
    private static boolean intoAnotherForm(JsonNode value, String kbLandlord) {
        String landlord = value.path("landlord").asText("").trim();
        if (landlord.isEmpty() || kbLandlord == null) return false;
        String own = uuidOf(kbLandlord.trim());
        String other = uuidOf(landlord);
        return !own.equals(NIL_UUID) && !other.equals(NIL_UUID) && !other.equalsIgnoreCase(own);
    }

    private static String resolve(String type, Place place, TargetHtmlIds ids) {
        return resolvePlace(type, place, ids);
    }

    /** The id of the table, row or cell of this type at a place in one document's HTML, or null. */
    static String resolvePlace(String type, Place place, TargetHtmlIds ids) {
        if (place == null || place.table() == null) return null;
        return switch (type) {
            case "tableCell" -> place.row() == null || place.cell() == null ? null : ids.cell(place.table(), place.row(), place.cell());
            case "tableRow", "entityRow" -> place.row() == null ? null : ids.row(place.table(), place.row());
            case "tableColumn" -> place.row() != null || place.cell() == null ? null : ids.column(place.table(), place.cell());
            case "table" -> ids.table(place.table());
            case "section" -> place.row() == null ? ids.section(place.table()) : null;
            default -> null;
        };
    }

    public static String uuidOf(String landlord) {
        if (landlord == null) return NIL_UUID;
        return landlord.substring(landlord.lastIndexOf('/') + 1);
    }

    /** Compact JSON for the script element; "<" is escaped so no text can end the element early. */
    public static String scriptJson(ArrayNode rules) {
        return rules.toString().replace("<", "\\u003c");
    }
}
