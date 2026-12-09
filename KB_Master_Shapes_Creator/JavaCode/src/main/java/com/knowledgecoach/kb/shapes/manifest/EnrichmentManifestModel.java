package com.knowledgecoach.kb.shapes.manifest;

import java.util.ArrayList;
import java.util.List;

/** JSON shape of enrichment_manifest.json, as written by the input-package processor. */
public final class EnrichmentManifestModel {

    private EnrichmentManifestModel() {}

    public static final class EnrichmentManifest {
        public String buildId;
        public String sourceManifest;
        public String sourceManifestSha256;
        public String startedAt;
        public String completedAt;
        public String status;
        public int expectedDocuments;
        public int enrichedDocuments;
        public int pairedDocuments;
        public int htmlOnlyDocuments;
        public int skippedWordOnlyDocuments;
        public int failedDocuments;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public int totalWarnings;
        public List<String> validationErrors = new ArrayList<>();
        public List<DocumentResult> documents = new ArrayList<>();
    }

    public static final class DocumentResult {
        public String title;
        public String documentCode;
        public String mode;
        public String status;
        public String startedAt;
        public String completedAt;
        public long elapsedMillis;
        public String wordSource;
        public String wordSourceSha256;
        public String htmlSource;
        public String htmlSourceSha256;
        public String outputRelativePath;
        public String outputSha256;
        public long outputBytes;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public boolean semanticRulesMatch;
        public int objects;
        public int comments;
        public int relationships;
        public int htmlObjects;
        public int tablesMatched;
        public int rowsEnriched;
        public int cellsEnriched;
        public int inputControls;
        public int sectionParts;
        public int crossReferences;
        public int numLevelElements;
        public int warnings;
        public List<String> warningMessages = new ArrayList<>();
        public String exceptionType;
        public String message;
    }
}
