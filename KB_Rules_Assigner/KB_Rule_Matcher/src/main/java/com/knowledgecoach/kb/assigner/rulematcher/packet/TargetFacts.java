package com.knowledgecoach.kb.assigner.rulematcher.packet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Purpose: the visible tables, comments, table kinds and row types of a target, for passes that read the whole form.
 * Place: a public face of {@link TargetView}, so pass 1 packets keep their exact content; reads the enriched JSON only.
 * Contract: table, row and cell numbers are 1-based visible HTML order; an update-enabled table is customizable.
 * Verification: TargetFactsTest.
 */
public final class TargetFacts {
    public static final String CUSTOMIZABLE = "customizable";
    public static final String STANDARD = "standard";

    private final TargetView view;

    private TargetFacts(TargetView view) {
        this.view = view;
    }

    public static TargetFacts load(Path enrichedFile, ObjectMapper mapper) throws Exception {
        return new TargetFacts(TargetView.load(enrichedFile, mapper));
    }

    public int tableCount() {
        return view.grids.size();
    }

    /** The rows of table t (1-based), each a list of capped cell texts. */
    public List<List<String>> rows(int t) {
        return view.grids.get(t - 1);
    }

    /** CUSTOMIZABLE or STANDARD. */
    public String kind(int t) {
        return view.tableKinds.get(t - 1);
    }

    /** Row number to enriched row type (header, answer) for table t; rows without a type are absent. */
    public Map<Integer, String> rowTypes(int t) {
        return view.rowTypes.getOrDefault(t, Map.of());
    }

    /** The author's comments as the pass 1 packet carries them: location, type, text and anchored text. */
    public ArrayNode comments() {
        return view.comments;
    }
}
