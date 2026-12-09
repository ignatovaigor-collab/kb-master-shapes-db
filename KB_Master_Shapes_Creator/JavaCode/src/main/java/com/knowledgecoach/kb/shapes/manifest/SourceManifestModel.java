package com.knowledgecoach.kb.shapes.manifest;

import java.util.ArrayList;
import java.util.List;

/** JSON shape of source_manifest.json, as written by the input-package processor. */
public final class SourceManifestModel {

    private SourceManifestModel() {}

    public static final class Manifest {
        public String buildId;
        public String createdAt;
        public String status;
        public String artifactRoot;
        public String stagingRoot;
        public List<PackageEntry> packages = new ArrayList<>();
        public Totals totals;
        public List<String> blockingIssues = new ArrayList<>();
    }

    public static final class PackageEntry {
        public String title;
        public String rootPath;
        public List<Artifact> artifacts = new ArrayList<>();
        public List<DocumentEntry> documents = new ArrayList<>();
        public PackageCounts counts;
        public List<String> blockingIssues = new ArrayList<>();
    }

    public static final class Artifact {
        public String artifactType;
        public String documentCode;
        public String absolutePath;
        public String packageRelativePath;
        public long sizeBytes;
        public String modifiedAt;
        public String sha256;
        public Boolean rulesScriptPresent;
        public Integer groundTruthRuleCount;
        public String rulesParseError;
    }

    public static final class DocumentEntry {
        public String documentCode;
        public String pairingStatus;
        public List<Artifact> wordArtifacts = new ArrayList<>();
        public List<Artifact> htmlArtifacts = new ArrayList<>();
        public boolean rulesScriptPresent;
        public int groundTruthRuleCount;
        public String rulesParseError;
        public List<String> issues = new ArrayList<>();
    }

    public static final class PackageCounts {
        public int artifacts;
        public int wordFiles;
        public int htmlFiles;
        public int metadataFiles;
        public int entityListFiles;
        public int genSumFiles;
        public int pairedDocuments;
        public int htmlOnlyGroundTruthDocuments;
        public int wordOnlyDocuments;
        public int ambiguousDocuments;
        public int groundTruthRuleInstances;
    }

    public static final class Totals {
        public int packageCount;
        public int artifacts;
        public int wordFiles;
        public int htmlFiles;
        public int metadataFiles;
        public int entityListFiles;
        public int genSumFiles;
        public int pairedDocuments;
        public int htmlOnlyGroundTruthDocuments;
        public int wordOnlyDocuments;
        public int ambiguousDocuments;
        public int groundTruthRuleInstances;
        public int blockingIssueCount;
    }
}
