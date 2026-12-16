package com.knowledgecoach.kb.assigner.parentselector;

/** Size, control count and normalized text of one canonical table of a KB document. */
public record KbTableProfile(
        int ordinal, String id, String label, int rows, int columns, int cells, int controls, String normalizedText) {}
