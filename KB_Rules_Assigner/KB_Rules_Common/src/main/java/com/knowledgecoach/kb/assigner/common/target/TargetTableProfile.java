package com.knowledgecoach.kb.assigner.common.target;

/** Size, text and control counts of one visible target table; the evidence the parent selector compares. */
public record TargetTableProfile(
        int ordinal, String id, String label,
        int rows, int columns, int cells, int controls, String normalizedText) {}
