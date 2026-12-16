package com.knowledgecoach.kb.assigner.common.handoff;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Purpose: the documents of one title with their confirmed KB parent, so a reference into a KB form can be followed.
 * Place: written by the Studio per title; match-rules reads target files, export-cms the HTML and Metadata files.
 * Contract: a sibling of KB document X is a title document whose confirmed parent is X; paths are absolute or null.
 * Verification: SiblingIndexTest.
 */
public record SiblingIndex(List<Sibling> siblings) {

    public static final SiblingIndex EMPTY = new SiblingIndex(List.of());

    /** One document of the title: its code, its confirmed KB parent, and its enriched JSON, clean HTML and Metadata sidecar. */
    public record Sibling(String code, long parentDocumentId, String target, String html, String metadata) {}

    public SiblingIndex {
        siblings = siblings == null ? List.of() : List.copyOf(siblings);
    }

    public static SiblingIndex read(Path file) throws IOException {
        return HandoffJson.read(file, SiblingIndex.class);
    }

    /** The title documents whose confirmed parent is this KB document. */
    public List<Sibling> ofParent(long kbDocumentId) {
        return siblings.stream().filter(s -> s.parentDocumentId() == kbDocumentId).toList();
    }

    /** The title document with this code, or null. */
    public Sibling byCode(String code) {
        return siblings.stream().filter(s -> s.code().equalsIgnoreCase(code)).findFirst().orElse(null);
    }
}
