package com.knowledgecoach.kb.assigner.rulematcher.markup;

/**
 * Purpose: the size limits of the markup packets: how many rows one call decides and how many KB tables it may show.
 * Place: read by {@link MarkupPacketSource}; the command line does not expose it yet.
 * Contract: a row 1 typed header is not judged (the first window starts at row 2), else it starts at row 1.
 */
public record MarkupConfig(int judgeRows, int maxKbTables) {

    public static final MarkupConfig DEFAULT = new MarkupConfig(80, 3);

    public MarkupConfig {
        if (judgeRows < 1 || maxKbTables < 1) throw new IllegalArgumentException("Markup limits must be positive");
    }

    public MarkupConfig withJudgeRows(int rows) {
        return new MarkupConfig(rows, maxKbTables);
    }
}
