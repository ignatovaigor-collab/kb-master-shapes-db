package com.knowledgecoach.kb.assigner.common.target;

import java.util.List;

/** One visible table cell with 1-based row and cell ordinals, normalized text and its controls. */
public record TargetCell(
        String id, int rowOrdinal, int cellOrdinal, int rowSpan, int columnSpan,
        String text, String controlSignature, List<TargetControl> controls) {}
