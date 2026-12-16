package com.knowledgecoach.kb.assigner.ruleconsolidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CmsExporterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KB_LANDLORD = "http://wolterskluwer.com/taakc/kb-form";
    private static final String TARGET_LANDLORD = "http://wolterskluwer.com/taakc/target-form";
    private static final String HTML = "<html><body><table id=\"t1\"><tr id=\"r1\"><th id=\"c11\">A</th><th id=\"c12\">B</th></tr>"
            + "<tr id=\"r2\"><td id=\"c21\">x</td><td id=\"c22\">y</td></tr></table>"
            + "<script id=\"rules\" type=\"application/json\">[]</script></body></html>";

    private KbDatabase kb;

    @BeforeEach
    void kb(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("kb.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_document (build_id TEXT, document_id INTEGER, landlord_uri TEXT)");
            s.executeUpdate("INSERT INTO ref_document VALUES ('b1', 5, '" + KB_LANDLORD + "')");
            s.executeUpdate("CREATE TABLE ref_rule_instance (build_id TEXT, document_id INTEGER, source_rule_instance_id TEXT, raw_rule_json TEXT)");
            try (PreparedStatement p = c.prepareStatement("INSERT INTO ref_rule_instance VALUES ('b1', 5, ?, ?)")) {
                p.setString(1, "S1");
                p.setString(2, rule("S1", "<b>"));
                p.executeUpdate();
                p.setString(1, "S2");
                p.setString(2, foreignRule());
                p.executeUpdate();
            }
        }
        kb = KbDatabase.open(file);
    }

    private static final String OTHER_LANDLORD = "http://wolterskluwer.com/taakc/other-form";

    private static String foreignRule() {
        return "{\"ruleId\":\"R2\",\"humanReadableName\":\"Copy\",\"ruleInstanceId\":\"S2\",\"parameterGroups\":[{\"parameters\":["
                + "{\"parameterName\":\"Target\",\"providedValue\":{\"objectType\":\"tableCell\",\"objectId\":\"old\",\"landlord\":\"" + KB_LANDLORD + "\"}},"
                + "{\"parameterName\":\"Value Source\",\"providedValue\":{\"objectType\":\"tableCell\",\"objectId\":\"other-cell\",\"landlord\":\"" + OTHER_LANDLORD + "\"}}"
                + "]}]}";
    }

    private static String rule(String id, String name) {
        return "{\"ruleId\":\"R1\",\"humanReadableName\":\"" + name + "\",\"ruleInstanceId\":\"" + id + "\",\"parameterGroups\":[{\"parameters\":["
                + "{\"parameterName\":\"Target\",\"providedValue\":{\"objectType\":\"tableCell\",\"objectId\":\"old\",\"landlord\":\"" + KB_LANDLORD + "\"}},"
                + "{\"parameterName\":\"Reference\",\"providedValue\":{\"objectType\":\"tableCell\",\"objectId\":\"old\",\"landlord\":\"" + KB_LANDLORD + "\"}},"
                + "{\"parameterName\":\"Form\",\"providedValue\":{\"objectType\":\"targetForm\",\"objectId\":\"kb-form\",\"landlord\":\"" + KB_LANDLORD + "\"}}"
                + "]}]}";
    }

    private static ObjectNode consolidated(String items) throws Exception {
        return (ObjectNode) MAPPER.readTree("{\"documentCode\":\"X-1\",\"runId\":\"r1\",\"buildId\":\"b1\",\"parentDocumentId\":5,\"items\":[" + items + "]}");
    }

    private static String item(String id, boolean applied, String source, String placements) {
        return "{\"itemId\":\"" + id + "\",\"pass\":\"PLACEMENT\",\"applied\":" + applied + ",\"reason\":" + (applied ? "null" : "\"REJECT\"")
                + ",\"sourceRuleInstanceId\":\"" + source + "\",\"placements\":" + placements + "}";
    }

    private static JsonNode scriptRules(String html) throws Exception {
        return MAPPER.readTree(Jsoup.parse(html).selectFirst("script#rules").data());
    }

    @Test
    void appliedRulesGetTargetCellIdsAndOtherItemsAreLeftOut() throws Exception {
        ObjectNode result = consolidated(
                item("X-1-001", true, "S1", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":1},{\"key\":\"g0.p1.r0\",\"T\":1,\"R\":2,\"C\":2}]") + ","
                        + item("X-1-002", false, "S1", "[]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "X-1 form.html");

        JsonNode rules = scriptRules(export.html());
        assertEquals(1, rules.size());
        JsonNode params = rules.get(0).path("parameterGroups").get(0).path("parameters");
        assertEquals("c21", params.get(0).path("providedValue").path("objectId").asText());
        assertEquals("c22", params.get(1).path("providedValue").path("objectId").asText());
        assertEquals(TARGET_LANDLORD, params.get(0).path("providedValue").path("landlord").asText());
        assertEquals("target-form", params.get(2).path("providedValue").path("objectId").asText());
        assertFalse(rules.get(0).path("ruleInstanceId").asText().equals("S1"));
        assertEquals(1, export.summary().path("rulesExported").asInt());
        assertEquals(0, export.summary().path("placeholders").asInt());
        assertEquals(1, export.summary().path("rulesNotExported").path("PLACEMENT:REJECT").asInt());
    }

    @Test
    void appliedMarkupIsWrittenIntoTheHtmlAndCountedAndAnEntryForReviewIsOnlyCounted() throws Exception {
        String html = "<html><body><table id=\"t1\"><tr id=\"r1\"><th id=\"c11\">A</th><th id=\"c12\">B</th></tr>"
                + "<tr id=\"r2\"><td id=\"c21\">x</td><td id=\"c22\"></td></tr><tr id=\"r3\"><td id=\"c31\">z</td><td id=\"c32\"></td></tr></table>"
                + "<script id=\"rules\" type=\"application/json\">[]</script></body></html>";
        ObjectNode result = consolidated("");
        result.set("markup", MAPPER.readTree("{\"jobId\":\"fj-mk\",\"policy\":{\"controlsConfidence\":\"HIGH\",\"hierarchyConfidence\":\"HIGH\"},"
                + "\"controls\":[{\"T\":1,\"R\":2,\"C\":2,\"kind\":\"SIGNOFF\",\"cloneFrom\":null,\"applied\":true},"
                + "{\"T\":1,\"R\":3,\"C\":2,\"kind\":\"SELECT\",\"cloneFrom\":{\"kbT\":1,\"kbR\":2,\"kbC\":2},\"applied\":true},"
                + "{\"T\":1,\"R\":3,\"C\":1,\"kind\":\"TEXT\",\"cloneFrom\":null,\"applied\":false,\"reason\":\"BELOW_POLICY\"}],"
                + "\"hierarchy\":[{\"T\":1,\"R\":3,\"parentR\":2,\"level\":1,\"applied\":true}]}"));
        String select = "<select class=\"wk-field-select\" id=\"" + SourceControls.ID_PLACEHOLDER + "\"><option value=\"y\">Y</option></select>";

        CmsExporter.Export export = new CmsExporter(kb, MAPPER)
                .withControls((runId, buildId, parentId, refs) -> java.util.Map.of(new SourceControls.Ref(1, 2, 2), select))
                .export(result, html, TARGET_LANDLORD, "X-1 form.html");

        org.jsoup.nodes.Document doc = Jsoup.parse(export.html());
        assertEquals(1, doc.getElementById("c22").select("input[data-signoff]").size());
        assertEquals(1, doc.getElementById("c32").select("select > option").size());
        assertEquals("r2", doc.getElementById("r3").attr("data-row-parent"));
        assertEquals("level-1", doc.getElementById("r3").className());
        JsonNode markup = export.summary().path("markup");
        assertEquals("fj-mk", markup.path("jobId").asText());
        assertEquals(2, markup.path("controlsWritten").asInt());
        assertEquals(1, markup.path("rowsMadeChildren").asInt());
        assertEquals(1, markup.path("entriesForReview").asInt());
        assertEquals(0, markup.path("controlsSkipped").size());
    }

    @Test
    void aRunWithoutAMarkupSectionIsExportedAsBeforeAndNeedsNoControlSource() throws Exception {
        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(consolidated(""), HTML, TARGET_LANDLORD, "f.html");

        assertFalse(export.summary().has("markup"));
        assertFalse(export.html().contains("data-row-parent"));
        assertFalse(export.html().contains("<input"));
    }

    @Test
    void anUnresolvedCellBecomesTheNilPlaceholder() throws Exception {
        ObjectNode result = consolidated(item("X-1-001", true, "S1", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":9,\"C\":1}]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "f.html");

        JsonNode params = scriptRules(export.html()).get(0).path("parameterGroups").get(0).path("parameters");
        assertEquals(CmsRuleBuilder.NIL_UUID, params.get(0).path("providedValue").path("objectId").asText());
        assertEquals(CmsRuleBuilder.NIL_UUID, params.get(1).path("providedValue").path("objectId").asText());
        assertEquals(2, export.summary().path("placeholders").asInt());
        assertEquals(1, export.summary().path("rulesWithPlaceholders").asInt());
        assertEquals(1, export.summary().path("placeholdersByRole").path("Target").asInt());
    }

    @Test
    void aReferenceIntoAnotherFormIsKeptAsInTheKbNotReplacedByAPlaceholder() throws Exception {
        ObjectNode result = consolidated(item("X-1-001", true, "S2", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":1}]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "f.html");

        JsonNode params = scriptRules(export.html()).get(0).path("parameterGroups").get(0).path("parameters");
        assertEquals("c21", params.get(0).path("providedValue").path("objectId").asText());
        assertEquals(TARGET_LANDLORD, params.get(0).path("providedValue").path("landlord").asText());
        assertEquals("other-cell", params.get(1).path("providedValue").path("objectId").asText());
        assertEquals(OTHER_LANDLORD, params.get(1).path("providedValue").path("landlord").asText());
        assertEquals(0, export.summary().path("placeholders").asInt());
        assertEquals(1, export.summary().path("foreignObjectReferencesKeptFromKbSource").asInt());
        assertEquals(1, export.summary().path("foreignObjectReferencesByRole").path("Value Source").asInt());
    }

    private static final String NEW_LANDLORD = "http://wolterskluwer.com/taakc/new-form";

    private static ForeignLinks.Targets targets(String landlord, String idOrNull) {
        return new ForeignLinks.Targets() {
            @Override public String objectId(String siblingCode, String type, CmsRuleBuilder.Place place, String preferredId) {
                return idOrNull == null ? null : idOrNull + "-" + siblingCode + "-" + type + "-" + place.table() + "." + place.row() + "." + place.cell();
            }
            @Override public String landlord(String siblingCode) { return landlord; }
        };
    }

    private static ObjectNode withForeign(String status) throws Exception {
        ObjectNode result = consolidated(item("X-1-001", true, "S2", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":1}]"));
        result.set("foreignReferences", MAPPER.readTree("[{\"kbLandlord\":\"" + OTHER_LANDLORD + "\",\"kbObjectId\":\"other-cell\",\"status\":\""
                + status + "\",\"siblingCode\":\"CMP-100\",\"siblingObjectId\":\"s-1\",\"siblingAt\":{\"T\":1,\"R\":2,\"C\":2}}]"));
        return result;
    }

    @Test
    void aResolvedReferenceIntoAnotherFormMovesToTheNewEditionWithItsLandlord() throws Exception {
        CmsExporter.Export export = new CmsExporter(kb, MAPPER).withForeign(targets(NEW_LANDLORD, "id"))
                .export(withForeign("RESOLVED"), HTML, TARGET_LANDLORD, "f.html");

        JsonNode params = scriptRules(export.html()).get(0).path("parameterGroups").get(0).path("parameters");
        assertEquals("id-CMP-100-tableCell-1.2.2", params.get(1).path("providedValue").path("objectId").asText());
        assertEquals(NEW_LANDLORD, params.get(1).path("providedValue").path("landlord").asText());
        assertEquals("c21", params.get(0).path("providedValue").path("objectId").asText(), "the form's own cell is placed as before");
        assertEquals(1, export.summary().path("foreignObjectReferencesResolved").asInt());
        assertEquals(1, export.summary().path("foreignObjectResolvedByRole").path("Value Source").asInt());
        assertEquals(0, export.summary().path("foreignObjectReferencesKeptFromKbSource").asInt());
        assertEquals(0, export.summary().path("placeholders").asInt());
    }

    @Test
    void aReferenceThatIsNotResolvedOrCannotBeWrittenStaysAsTheKbHasIt() throws Exception {
        for (CmsExporter.Export export : new CmsExporter.Export[] {
                new CmsExporter(kb, MAPPER).withForeign(targets(NEW_LANDLORD, "id")).export(withForeign("LOW_SCORE"), HTML, TARGET_LANDLORD, "f.html"),
                new CmsExporter(kb, MAPPER).withForeign(targets(null, "id")).export(withForeign("RESOLVED"), HTML, TARGET_LANDLORD, "f.html"),
                new CmsExporter(kb, MAPPER).withForeign(targets(NEW_LANDLORD, null)).export(withForeign("RESOLVED"), HTML, TARGET_LANDLORD, "f.html"),
                new CmsExporter(kb, MAPPER).export(withForeign("RESOLVED"), HTML, TARGET_LANDLORD, "f.html")}) {
            JsonNode params = scriptRules(export.html()).get(0).path("parameterGroups").get(0).path("parameters");
            assertEquals("other-cell", params.get(1).path("providedValue").path("objectId").asText());
            assertEquals(OTHER_LANDLORD, params.get(1).path("providedValue").path("landlord").asText());
            assertEquals(1, export.summary().path("foreignObjectReferencesKeptFromKbSource").asInt());
            assertEquals(0, export.summary().path("foreignObjectReferencesResolved").asInt());
        }
    }

    @Test
    void theScriptIsInsertedWhenTheHtmlHasNone() throws Exception {
        String plain = "<html><body><table id=\"t1\"><tr id=\"r1\"><td id=\"c11\">A</td></tr></table></body></html>";
        ObjectNode result = consolidated(item("X-1-001", true, "S1", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":1,\"C\":1}]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, plain, TARGET_LANDLORD, "f.html");

        assertEquals(1, scriptRules(export.html()).size());
        assertTrue(export.html().indexOf("<script") < export.html().indexOf("</body>"));
    }

    @Test
    void lessThanInRuleTextCannotEndTheScript() throws Exception {
        ObjectNode result = consolidated(item("X-1-001", true, "S1", "[{\"key\":\"g0.p0.r0\",\"T\":1,\"R\":2,\"C\":1}]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "f.html");

        assertEquals("<b>", scriptRules(export.html()).get(0).path("humanReadableName").asText());
        assertFalse(export.html().contains("<b>"));
    }

    @Test
    void aSourceRuleMissingInTheKbIsCountedNotExported() throws Exception {
        ObjectNode result = consolidated(item("X-1-001", true, "GONE", "[]"));

        CmsExporter.Export export = new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "f.html");

        assertEquals(0, export.summary().path("rulesExported").asInt());
        assertEquals(1, export.summary().path("rulesNotExported").path("sourceRuleMissingInKb").asInt());
    }

    @Test
    void aResultWithoutAParentIsRefused() throws Exception {
        ObjectNode result = consolidated("");
        result.putNull("parentDocumentId");

        assertThrows(IllegalStateException.class, () -> new CmsExporter(kb, MAPPER).export(result, HTML, TARGET_LANDLORD, "f.html"));
    }

    @Test
    void landlordComesFromTheMetadataIdentifier() {
        String xml = "<properties><entry key=\"apollo:dcterms_identifier\"> http://wolterskluwer.com/taakc/abc </entry></properties>";
        assertEquals("http://wolterskluwer.com/taakc/abc", CmsExporter.landlordOf(xml));
        assertEquals(CmsExporter.NIL_LANDLORD, CmsExporter.landlordOf("<properties/>"));
        assertEquals(CmsExporter.NIL_LANDLORD, CmsExporter.landlordOf(null));
    }
}
