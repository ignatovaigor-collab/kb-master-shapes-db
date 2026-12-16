package com.knowledgecoach.kb.assigner.common.target;

import java.util.List;

/**
 * Purpose: a new document as the stages see it, with the answer-key rules removed.
 * Place: built by {@link TargetDocumentLoader}; groundTruthRemoved says whether the source had any to remove.
 */
public record TargetDocument(
        String documentCode, String sourceTitle, String landlordUri, String formUri,
        String sourcePath, String sourceSha256, String sanitizedJson,
        List<TargetTable> tables, List<TargetObject> objects,
        boolean groundTruthRemoved) {

    public TargetObject objectById(String id) {
        if (id == null) return null;
        for (TargetObject object : objects) if (id.equals(object.id())) return object;
        return null;
    }

    /** The object of a type at a sequence index, else the first one of that type with the same normalized text. */
    public TargetObject structuralObject(String objectType, int sequenceIndex, String normalizedText) {
        TargetObject best = null;
        for (TargetObject object : objects) {
            if (!objectType.equals(object.objectType())) continue;
            if (object.sequenceIndex() == sequenceIndex) return object;
            if (best == null && normalizedText != null && !normalizedText.isBlank()
                    && normalizedText.equals(object.normalizedText())) best = object;
        }
        return best;
    }
}
