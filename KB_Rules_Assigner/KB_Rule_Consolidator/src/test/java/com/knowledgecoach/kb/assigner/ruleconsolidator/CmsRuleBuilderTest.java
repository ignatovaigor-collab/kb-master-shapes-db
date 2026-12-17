package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;

class CmsRuleBuilderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KB = "http://wolterskluwer.com/taakc/0a1b2c3d-kb";
    private static final String TARGET = "http://wolterskluwer.com/taakc/target-form";
    private static final String OTHER = "http://wolterskluwer.com/taakc/9z8y7x6w-other";
    private static final String HTML = "<table id=\"t1\"><tr id=\"r1\"><td id=\"c11\">A</td></tr></table>";
    private static final CmsRuleBuilder.Place CELL = new CmsRuleBuilder.Place(1, 1, 1);

    private final CmsRuleBuilder builder = new CmsRuleBuilder();
    private final CmsRuleBuilder.Stats stats = new CmsRuleBuilder.Stats();

    private static String param(String name, String type, String objectId, String landlord) {
        return "{\"parameterName\":\"" + name + "\",\"providedValue\":{\"objectType\":\"" + type + "\",\"objectId\":\"" + objectId + "\""
                + (landlord == null ? "" : ",\"landlord\":\"" + landlord + "\"") + "}}";
    }

    private JsonNode build(String kbLandlord, Map<String, CmsRuleBuilder.Place> placed, String... params) throws Exception {
        JsonNode rule = MAPPER.readTree("{\"parameterGroups\":[{\"parameters\":[" + String.join(",", params) + "]}]}");
        return builder.build(rule, placed, TargetHtmlIds.from(Jsoup.parse(HTML)), TARGET, kbLandlord, "inst", stats)
                .path("parameterGroups").get(0).path("parameters");
    }

    @Test
    void aForeignReferenceIsKeptWhileALocalOneIsRewrittenOrBecomesAPlaceholder() throws Exception {
        JsonNode p = build(KB, Map.of("0.0", CELL),
                param("Target", "tableCell", "old", KB), param("Value Source", "tableCell", "other-cell", OTHER),
                param("Reference", "tableCell", "old2", KB));

        assertEquals("c11", p.get(0).path("providedValue").path("objectId").asText());
        assertEquals("other-cell", p.get(1).path("providedValue").path("objectId").asText());
        assertEquals(OTHER, p.get(1).path("providedValue").path("landlord").asText());
        assertEquals(CmsRuleBuilder.NIL_UUID, p.get(2).path("providedValue").path("objectId").asText());
        assertEquals(1, stats.keptForeignObjectReferences);
        assertEquals(1, stats.placeholders);
        assertEquals(1, stats.rulesWithPlaceholders);
    }

    @Test
    void aPlacementGivenForAForeignParameterIsIgnored() throws Exception {
        JsonNode p = build(KB, Map.of("0.0", CELL), param("Value Source", "tableCell", "other-cell", OTHER));

        assertEquals("other-cell", p.get(0).path("providedValue").path("objectId").asText());
        assertEquals(0, stats.placeholders);
    }

    @Test
    void foreignTableAndSectionReferencesAreKeptToo() throws Exception {
        JsonNode p = build(KB, Map.of(), param("Source Table", "table", "tbl", OTHER), param("Source", "section", "sec", OTHER));

        assertEquals("tbl", p.get(0).path("providedValue").path("objectId").asText());
        assertEquals("sec", p.get(1).path("providedValue").path("objectId").asText());
        assertEquals(2, stats.keptForeignObjectReferences);
    }

    @Test
    void aColumnParameterTakesTheIdOfTheTargetColElementOrBecomesAPlaceholder() throws Exception {
        String html = "<table id=\"t1\"><colgroup><col id=\"k1\"><col id=\"k2\"></colgroup><tr id=\"r1\"><td id=\"c11\">A</td></tr></table>";
        JsonNode rule = MAPPER.readTree("{\"parameterGroups\":[{\"parameters\":[" + param("Target Column", "tableColumn", "old", KB) + ","
                + param("Reference", "tableColumn", "old2", KB) + "," + param("Other", "tableColumn", "old3", KB) + "]}]}");
        Map<String, CmsRuleBuilder.Place> placed = Map.of("0.0", new CmsRuleBuilder.Place(1, null, 2),
                "0.1", new CmsRuleBuilder.Place(1, null, 3), "0.2", new CmsRuleBuilder.Place(1, 1, 1));
        JsonNode p = builder.build(rule, placed, TargetHtmlIds.from(Jsoup.parse(html)), TARGET, KB, "inst", stats)
                .path("parameterGroups").get(0).path("parameters");

        assertEquals("k2", p.get(0).path("providedValue").path("objectId").asText());
        assertEquals(CmsRuleBuilder.NIL_UUID, p.get(1).path("providedValue").path("objectId").asText());
        assertEquals(CmsRuleBuilder.NIL_UUID, p.get(2).path("providedValue").path("objectId").asText());
        assertEquals(2, stats.placeholders);
    }

    @Test
    void landlordsThatCannotTellUsAnotherFormCountAsLocal() throws Exception {
        String kbUpper = "http://wolterskluwer.com/taakc/0A1B2C3D-KB";
        for (String[] c : new String[][] {{null, OTHER}, {KB, null}, {CmsExporter.NIL_LANDLORD, OTHER}, {KB, CmsExporter.NIL_LANDLORD},
                {KB, kbUpper}}) {
            CmsRuleBuilder.Stats own = new CmsRuleBuilder.Stats();
            JsonNode rule = MAPPER.readTree("{\"parameterGroups\":[{\"parameters\":[" + param("Target", "tableCell", "old", c[1]) + "]}]}");
            JsonNode value = builder.build(rule, Map.of("0.0", CELL), TargetHtmlIds.from(Jsoup.parse(HTML)), TARGET, c[0], "inst", own)
                    .path("parameterGroups").get(0).path("parameters").get(0).path("providedValue");

            assertEquals("c11", value.path("objectId").asText(), c[0] + " / " + c[1]);
            assertEquals(0, own.keptForeignObjectReferences);
        }
    }
}
