package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.knowledgecoach.kb.assigner.common.handoff.SiblingIndex;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

/**
 * Purpose: the HTML and landlord of the title's other documents, so a resolved cross-form reference gets its new ids.
 * Place: built by the export-cms command from the sibling index; read lazily, once per document, by ForeignLinks.
 * Contract: a missing or unreadable file or a nil landlord gives null, so the reference stays as the KB has it.
 * Verification: SiblingHtmlTest.
 */
public final class SiblingHtml implements ForeignLinks.Targets {

    private record Parsed(Document document, TargetHtmlIds ids, String landlord) {}

    private final Map<String, SiblingIndex.Sibling> index = new HashMap<>();
    private final Map<String, Parsed> parsed = new HashMap<>();

    public SiblingHtml(SiblingIndex siblings) {
        for (SiblingIndex.Sibling s : siblings.siblings()) index.put(s.code().toUpperCase(java.util.Locale.ROOT), s);
    }

    private Parsed of(String code) {
        String key = code.toUpperCase(java.util.Locale.ROOT);
        if (parsed.containsKey(key)) return parsed.get(key);
        Parsed result = null;
        SiblingIndex.Sibling s = index.get(key);
        if (s != null && s.html() != null) {
            try {
                Path htmlPath = Path.of(s.html());
                if (!Files.isRegularFile(htmlPath)) {
                    parsed.put(key, null);
                    return null;
                }
                Document document = Jsoup.parse(Files.readString(htmlPath, StandardCharsets.UTF_8));
                String landlord = CmsExporter.NIL_LANDLORD;
                if (s.metadata() != null && Files.isRegularFile(Path.of(s.metadata()))) {
                    landlord = CmsExporter.landlordOf(Files.readString(Path.of(s.metadata()), StandardCharsets.UTF_8));
                }
                result = new Parsed(document, TargetHtmlIds.from(document), landlord);
            } catch (IOException | java.nio.file.InvalidPathException e) {
                result = null;
            }
        }
        parsed.put(key, result);
        return result;
    }

    @Override
    public String objectId(String siblingCode, String type, CmsRuleBuilder.Place place, String preferredId) {
        Parsed p = of(siblingCode);
        if (p == null) return null;
        if (preferredId != null && p.document().getElementById(preferredId) != null) return preferredId;
        return CmsRuleBuilder.resolvePlace(type, place, p.ids());
    }

    @Override
    public String landlord(String siblingCode) {
        Parsed p = of(siblingCode);
        return p == null || CmsExporter.NIL_LANDLORD.equals(p.landlord()) ? null : p.landlord();
    }
}
