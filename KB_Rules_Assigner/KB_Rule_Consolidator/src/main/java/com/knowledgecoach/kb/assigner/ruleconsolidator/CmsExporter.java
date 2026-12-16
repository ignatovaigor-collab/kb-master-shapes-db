package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;

/**
 * Purpose: writes the KC CMS import file: the clean target HTML with its rules script and markup filled in.
 * Place: the Studio's KcCmsExportService, fed by a consolidated result and the source rules from SourceRules.
 * Contract: only applied items and markup entries are exported; the input HTML is never changed on disk.
 * Verification: CmsExporterTest.
 */
public final class CmsExporter {

    private static final Pattern RULES_SCRIPT = Pattern.compile(
            "(<script\\s+id=\"rules\"\\s+type=\"application/json\">)(.*?)(</script>)", Pattern.DOTALL);
    private static final Pattern IDENTIFIER = Pattern.compile(
            "<entry key=\"apollo:dcterms_identifier\">\\s*([^<\\s]+)\\s*</entry>");
    public static final String NIL_LANDLORD = "http://wolterskluwer.com/taakc/" + CmsRuleBuilder.NIL_UUID;

    public record Export(String html, ObjectNode summary) {
        public byte[] bytes() { return html.getBytes(StandardCharsets.UTF_8); }
    }

    private final SourceRules.Loader sources;
    private final ObjectMapper mapper;
    private final CmsRuleBuilder builder = new CmsRuleBuilder();
    private SourceControls.Loader controls = (runId, buildId, parentId, refs) -> Map.of();
    private ForeignLinks.Targets foreignTargets;

    public CmsExporter(KbDatabase kb, ObjectMapper mapper) {
        this(SourceRules.fromKb(kb, mapper), mapper);
    }

    public CmsExporter(SourceRules.Loader sources, ObjectMapper mapper) {
        this.sources = sources;
        this.mapper = mapper;
    }

    /** Where the drop-down controls that markup entries copy come from; without it such entries are left out and counted. */
    public CmsExporter withControls(SourceControls.Loader loader) {
        this.controls = loader;
        return this;
    }

    /** Where the title's other documents keep their HTML and landlord; without it every reference into another form is kept as the KB has it. */
    public CmsExporter withForeign(ForeignLinks.Targets targets) {
        this.foreignTargets = targets;
        return this;
    }

    /** The form's own identifier from its Metadata sidecar text; the nil landlord when there is none. */
    public static String landlordOf(String metadataXml) {
        if (metadataXml == null) return NIL_LANDLORD;
        Matcher matcher = IDENTIFIER.matcher(metadataXml);
        return matcher.find() ? matcher.group(1) : NIL_LANDLORD;
    }

    public Export export(ObjectNode consolidated, String htmlText, String targetLandlord, String fileName) throws Exception {
        JsonNode parent = consolidated.path("parentDocumentId");
        if (parent.isNull() || parent.isMissingNode()) throw new IllegalStateException("The result has no KB source document");
        String buildId = consolidated.path("buildId").asText(null);
        if (buildId == null) throw new IllegalStateException("The result does not name the KB build its run used");
        long parentId = parent.asLong();

        List<JsonNode> applied = new ArrayList<>();
        for (JsonNode item : consolidated.path("items")) if (item.path("applied").asBoolean()) applied.add(item);
        SourceRules.Data source = sources.load(consolidated.path("runId").asText(), buildId, parentId, SourceRules.appliedSources(consolidated));
        String kbLandlord = source.landlord();
        Map<String, JsonNode> rawRules = source.rules();
        TargetHtmlIds ids = TargetHtmlIds.from(Jsoup.parse(htmlText));
        CmsRuleBuilder.Stats stats = new CmsRuleBuilder.Stats();
        ForeignLinks links = foreignTargets == null ? ForeignLinks.NONE : ForeignLinks.from(consolidated, foreignTargets);
        ArrayNode rules = mapper.createArrayNode();
        int missingRule = 0;
        for (JsonNode item : applied) {
            JsonNode raw = rawRules.get(item.path("sourceRuleInstanceId").asText());
            if (raw == null) { missingRule++; continue; }
            Map<String, CmsRuleBuilder.Place> placed = new HashMap<>();
            for (JsonNode p : item.path("placements")) {
                placed.put(CmsRuleBuilder.positionOf(p.path("key").asText()), new CmsRuleBuilder.Place(
                        p.path("T").isNull() ? null : p.path("T").asInt(), p.path("R").isNull() ? null : p.path("R").asInt(),
                        p.path("C").isNull() ? null : p.path("C").asInt()));
            }
            String instanceId = UUID.nameUUIDFromBytes((consolidated.path("runId").asText() + "|" + item.path("itemId").asText())
                    .getBytes(StandardCharsets.UTF_8)).toString();
            rules.add(builder.build(raw, placed, ids, targetLandlord, kbLandlord, instanceId, stats, links));
        }

        String json = CmsRuleBuilder.scriptJson(rules);
        Matcher matcher = RULES_SCRIPT.matcher(htmlText);
        String html = matcher.find()
                ? htmlText.substring(0, matcher.start(2)) + json + htmlText.substring(matcher.end(2))
                : insertScript(htmlText, json);

        JsonNode markup = consolidated.path("markup");
        MarkupHtml.Stats markupStats = new MarkupHtml.Stats();
        if (markup.isObject()) {
            Map<SourceControls.Ref, String> clones = controls.load(consolidated.path("runId").asText(), buildId, parentId, SourceControls.refs(consolidated));
            html = MarkupHtml.apply(html, ids, markup, consolidated.path("runId").asText(), clones, markupStats);
        }

        ObjectNode summary = mapper.createObjectNode();
        summary.put("documentCode", consolidated.path("documentCode").asText());
        summary.put("runId", consolidated.path("runId").asText());
        summary.put("fileName", fileName);
        summary.put("rulesExported", rules.size());
        ObjectNode excluded = summary.putObject("rulesNotExported");
        for (Map.Entry<String, Integer> e : notApplied(consolidated).entrySet()) excluded.put(e.getKey(), e.getValue());
        if (missingRule > 0) excluded.put("sourceRuleMissingInKb", missingRule);
        summary.put("rulesWithPlaceholders", stats.rulesWithPlaceholders);
        summary.put("placeholders", stats.placeholders);
        ObjectNode byRole = summary.putObject("placeholdersByRole");
        stats.placeholderByRole.forEach(byRole::put);
        summary.put("kcFormReferencesKeptFromKbSource", stats.keptKcFormReferences);
        summary.put("foreignObjectReferencesKeptFromKbSource", stats.keptForeignObjectReferences);
        ObjectNode foreignByRole = summary.putObject("foreignObjectReferencesByRole");
        stats.foreignObjectByRole.forEach(foreignByRole::put);
        summary.put("foreignObjectReferencesResolved", stats.resolvedForeignObjectReferences);
        ObjectNode resolvedByRole = summary.putObject("foreignObjectResolvedByRole");
        stats.resolvedForeignByRole.forEach(resolvedByRole::put);
        summary.put("targetLandlord", targetLandlord);
        summary.put("placeholderObjectId", CmsRuleBuilder.NIL_UUID);
        if (markup.isObject()) summary.set("markup", markupSummary(markup, markupStats));
        return new Export(html, summary);
    }

    private ObjectNode markupSummary(JsonNode markup, MarkupHtml.Stats stats) {
        ObjectNode out = mapper.createObjectNode();
        out.put("jobId", markup.path("jobId").asText());
        out.set("policy", markup.path("policy"));
        out.put("controlsWritten", stats.controlsWritten);
        ObjectNode controlsSkipped = out.putObject("controlsSkipped");
        stats.controlsSkipped.forEach(controlsSkipped::put);
        out.put("rowsMadeChildren", stats.rowsMadeChildren);
        ObjectNode rowsSkipped = out.putObject("rowsSkipped");
        stats.rowsSkipped.forEach(rowsSkipped::put);
        int forReview = 0;
        for (String kind : new String[] {"controls", "hierarchy"}) {
            for (JsonNode entry : markup.path(kind)) if (!entry.path("applied").asBoolean()) forReview++;
        }
        out.put("entriesForReview", forReview);
        return out;
    }

    private static Map<String, Integer> notApplied(ObjectNode consolidated) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (JsonNode item : consolidated.path("items")) {
            if (!item.path("applied").asBoolean()) out.merge(item.path("pass").asText() + ":" + item.path("reason").asText("NONE"), 1, Integer::sum);
        }
        return out;
    }

    private static String insertScript(String text, String json) {
        String element = "<script id=\"rules\" type=\"application/json\">" + json + "</script>";
        int body = text.lastIndexOf("</body>");
        return body < 0 ? text + element : text.substring(0, body) + element + text.substring(body);
    }
}
