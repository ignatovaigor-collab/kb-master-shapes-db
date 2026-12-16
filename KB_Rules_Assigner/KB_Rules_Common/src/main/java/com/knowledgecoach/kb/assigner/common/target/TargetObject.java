package com.knowledgecoach.kb.assigner.common.target;

/** A canonical or HTML object of the target (paragraph, table, row, cell) with its place and normalized text. */
public record TargetObject(
        String id, String objectType, String sourceLayer, int sequenceIndex,
        Integer tableOrdinal, Integer rowOrdinal, Integer cellOrdinal,
        String normalizedText) {}
