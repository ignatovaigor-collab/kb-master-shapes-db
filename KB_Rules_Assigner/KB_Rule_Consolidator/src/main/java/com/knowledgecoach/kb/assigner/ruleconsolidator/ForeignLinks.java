package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Purpose: the references into other KB forms that the matcher resolved to this title's new edition.
 * Place: built by CmsExporter from the consolidated result; CmsRuleBuilder asks it to rewrite a kept foreign reference.
 * Contract: only RESOLVED entries count, and only when the sibling's object id and landlord are known.
 * Verification: CmsExporterTest, SiblingHtmlTest.
 */
public final class ForeignLinks {

    /** Where the sibling documents' HTML and Metadata give the id and the landlord of a resolved reference. */
    public interface Targets {
        /** The id of the table, row or cell of this type in the sibling's HTML (the preferred one if there), or null. */
        String objectId(String siblingCode, String type, CmsRuleBuilder.Place place, String preferredId);

        /** The sibling's own landlord from its Metadata sidecar, or null when it has none. */
        String landlord(String siblingCode);
    }

    public static final ForeignLinks NONE = new ForeignLinks(Map.of(), new Targets() {
        @Override public String objectId(String siblingCode, String type, CmsRuleBuilder.Place place, String preferredId) { return null; }
        @Override public String landlord(String siblingCode) { return null; }
    });

    private record Link(String siblingCode, String siblingObjectId, CmsRuleBuilder.Place place) {}

    private final Map<String, Link> links;
    private final Targets targets;

    private ForeignLinks(Map<String, Link> links, Targets targets) {
        this.links = links;
        this.targets = targets;
    }

    /** The RESOLVED entries of the result's foreignReferences, keyed by the other form's landlord id and object id. */
    public static ForeignLinks from(JsonNode consolidated, Targets targets) {
        Map<String, Link> links = new HashMap<>();
        for (JsonNode f : consolidated.path("foreignReferences")) {
            if (!"RESOLVED".equals(f.path("status").asText())) continue;
            JsonNode at = f.path("siblingAt");
            links.put(key(f.path("kbLandlord").asText(), f.path("kbObjectId").asText()), new Link(f.path("siblingCode").asText(),
                    f.path("siblingObjectId").isTextual() ? f.path("siblingObjectId").asText() : null,
                    new CmsRuleBuilder.Place(at.path("T").isInt() ? at.path("T").asInt() : null,
                            at.path("R").isInt() ? at.path("R").asInt() : null, at.path("C").isInt() ? at.path("C").asInt() : null)));
        }
        return links.isEmpty() ? NONE : new ForeignLinks(links, targets);
    }

    static String key(String landlord, String objectId) {
        return CmsRuleBuilder.uuidOf(landlord.trim()).toLowerCase(Locale.ROOT) + "|" + objectId;
    }

    /** Points the reference at the sibling's object and landlord; false (no change) if unresolved or unwritable. */
    boolean rewrite(ObjectNode value, String type) {
        Link link = links.get(key(value.path("landlord").asText(""), value.path("objectId").asText("")));
        if (link == null) return false;
        String landlord = targets.landlord(link.siblingCode());
        String id = targets.objectId(link.siblingCode(), type, link.place(), link.siblingObjectId());
        if (landlord == null || id == null) return false;
        value.put("objectId", id);
        value.put("landlord", landlord);
        return true;
    }
}
