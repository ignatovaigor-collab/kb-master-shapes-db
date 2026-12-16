package com.knowledgecoach.kb.assigner.rulematcher.extension;

/**
 * Purpose: the thresholds that decide which rows become extension candidates, and how many go into one model call.
 * Place: from the experiment's ext_candidates.py (DENSITY 0.9, MINKB 3, 3 examples); the chunk size is new.
 * Contract: density is the share of the KB table's body rows with the rule; minKbRows is the least number of such rows.
 */
public record ExtensionConfig(double density, int minKbRows, int maxExamples, int maxCandidatesPerChunk) {

    public static final ExtensionConfig DEFAULT = new ExtensionConfig(0.9, 3, 3, 80);

    public ExtensionConfig {
        if (density < 0 || density > 1) throw new IllegalArgumentException("density must be between 0 and 1");
        if (minKbRows < 1 || maxExamples < 1 || maxCandidatesPerChunk < 1) {
            throw new IllegalArgumentException("minKbRows, maxExamples and maxCandidatesPerChunk must be positive");
        }
    }

    public ExtensionConfig withDensity(double value) {
        return new ExtensionConfig(value, minKbRows, maxExamples, maxCandidatesPerChunk);
    }

    public ExtensionConfig withMinKbRows(int value) {
        return new ExtensionConfig(density, value, maxExamples, maxCandidatesPerChunk);
    }
}
