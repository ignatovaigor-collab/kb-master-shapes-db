package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purpose: the one-line index of the rules: id, name, Purpose line and the first guidance line of each card.
 * Place: built once per run from the cards file the packets use; the suggestion pass offers it to the model.
 * Contract: use-when is the first RULE GUIDANCE bullet or checklist item 3; a card lacking it or Purpose fails.
 * Verification: RuleIndexTest.
 */
public final class RuleIndex {

    /** One rule of the index; observed is the card header's observed-pattern confidence, null when the card has none. */
    public record Entry(String ruleId, String name, String observed, String purpose, String useWhen) {}

    private static final Pattern PURPOSE = Pattern.compile("^Purpose: (.+)$", Pattern.MULTILINE);
    private static final Pattern USE_WHEN = Pattern.compile("^3\\. (.+)$", Pattern.MULTILINE);
    private static final Pattern FIRST_GUIDANCE = Pattern.compile("^RULE GUIDANCE\\n- (.+)$", Pattern.MULTILINE);

    private final List<Entry> entries;
    private final String sourceSha256;

    private RuleIndex(List<Entry> entries, String sourceSha256) {
        this.entries = entries;
        this.sourceSha256 = sourceSha256;
    }

    public static RuleIndex load(ObjectMapper mapper, Path catalogFile, Path cardsFile) throws IOException {
        RuleContext context = new RuleContext(mapper, catalogFile, cardsFile);
        List<Entry> entries = new ArrayList<>();
        for (RuleContext.Card card : context.allCards()) {
            Matcher purpose = PURPOSE.matcher(card.tier3());
            if (!purpose.find()) throw new IOException("Rule card \"" + card.name() + "\" has no Purpose line");
            Matcher useWhen = FIRST_GUIDANCE.matcher(card.tier3());
            if (!useWhen.find()) {
                useWhen = USE_WHEN.matcher(card.tier3());
                if (!useWhen.find()) throw new IOException("Rule card \"" + card.name() + "\" has no RULE GUIDANCE bullet or checklist item 3");
            }
            entries.add(new Entry(card.ruleId(), card.name(), card.observed(), purpose.group(1).strip(), useWhen.group(1).strip()));
        }
        return new RuleIndex(List.copyOf(entries), context.cardsSha256());
    }

    public List<Entry> entries() {
        return entries;
    }

    /** Identifies the cards the index was built from, so a stored result can say which index it saw. */
    public String sourceSha256() {
        return sourceSha256;
    }

    /** The rules the model may be offered: an allowed observed confidence and not one of the excluded rules. */
    public List<Entry> offered(Set<String> allowedObserved, Set<String> excludedRuleIds) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.observed() != null && allowedObserved.contains(e.observed()) && !excludedRuleIds.contains(e.ruleId())) out.add(e);
        }
        return out;
    }

    /** The packet's `ruleIndex`: id, name, purpose and use-when of each offered rule; the observed label stays out. */
    public static ArrayNode toJson(ObjectMapper mapper, List<Entry> offered) {
        ArrayNode out = mapper.createArrayNode();
        for (Entry e : offered) {
            ObjectNode o = out.addObject();
            o.put("ruleId", e.ruleId());
            o.put("name", e.name());
            o.put("purpose", e.purpose());
            o.put("useWhen", e.useWhen());
        }
        return out;
    }
}
