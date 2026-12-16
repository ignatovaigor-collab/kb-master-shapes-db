package com.knowledgecoach.kb.assigner.common.target;

import java.util.List;

/** One table row; role is HEADER, INPUT (has a control) or BODY. */
public record TargetRow(String id, int ordinal, String role, List<TargetCell> cells) {}
