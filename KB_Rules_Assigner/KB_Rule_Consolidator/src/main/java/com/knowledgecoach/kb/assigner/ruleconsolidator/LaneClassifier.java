package com.knowledgecoach.kb.assigner.ruleconsolidator;

import java.util.List;

/**
 * Purpose: gives a pass 1 decision its review lane: FLAGGED, DECIDE, ACCEPT_CANDIDATE or QUICK_CHECK.
 * Place: the Studio's JudgementService.lane without the engine-agreement lanes; see Agreement for that signal.
 * Contract: a flag other than SOURCE_OUTSIDE_DOCUMENT is a real flag; an unusable decision is always FLAGGED.
 * Verification: ConsolidatorTest.
 */
final class LaneClassifier {

    private LaneClassifier() {}

    static String placement(String verdict, String confidence, boolean usable, List<String> flags) {
        if (!usable) return "FLAGGED";
        if (!"ASSIGN".equals(verdict)) return "DECIDE";
        for (String flag : flags) if (!flag.startsWith("SOURCE_OUTSIDE_DOCUMENT")) return "FLAGGED";
        return "HIGH".equals(confidence) ? "ACCEPT_CANDIDATE" : "QUICK_CHECK";
    }
}
