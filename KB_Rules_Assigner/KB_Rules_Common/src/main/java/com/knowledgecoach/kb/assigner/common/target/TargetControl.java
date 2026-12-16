package com.knowledgecoach.kb.assigner.common.target;

import java.util.List;

/** An input control found in a target cell; options are the answer choices of a select. */
public record TargetControl(String type, String optionSignature, List<String> options) {}
