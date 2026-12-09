package com.knowledgecoach.kb.shapes.manifest;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** JSON shape of validation/completeness_manifest.json, as written by the input-package processor. */
public final class CompletenessManifestModel {

    private CompletenessManifestModel() {}

    public static final class AuditManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String sourceManifestSha256;
        public String enrichmentManifestSha256;
        public int expectedDocuments;
        public int documentsAudited;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public long parameterGroups;
        public long parameters;
        public long providedValues;
        public long objectReferences;
        public long resolvedObjectReferences;
        public long unresolvedObjectReferences;
        public long canonicalObjects;
        public long htmlObjects;
        public long sourceInputControls;
        public long canonicalInputControls;
        public long comments;
        public long relationships;
        public int enrichmentWarnings;
        public int copiedArtifacts;
        public long copiedBytes;
        public int metadataFiles;
        public int entityAndRiskFiles;
        public List<DocumentAudit> documents = new ArrayList<>();
        public List<ArtifactSnapshot> metadataArtifacts = new ArrayList<>();
        public List<ArtifactSnapshot> entityArtifacts = new ArrayList<>();
        public Map<String, ResolutionCounts> referenceResolutionByType = new TreeMap<>();
        public List<UnresolvedReference> unresolvedReferences = new ArrayList<>();
        public List<String> errors = new ArrayList<>();

        @JsonIgnore
        public Map<String, Set<String>> cmsObjectsByLandlord = new HashMap<>();
        @JsonIgnore
        public Set<String> formUris = new HashSet<>();
        @JsonIgnore
        public Set<String> landlordUris = new HashSet<>();
        @JsonIgnore
        public Set<String> knownEntityKeys = new HashSet<>();
    }

    public static final class DocumentAudit {
        public String title;
        public String documentCode;
        public String extractionMode;
        public String enrichedRelativePath;
        public String enrichedSha256;
        public String landlordUri;
        public String formUri;
        public int groundTruthRules;
        public long parameterGroups;
        public long parameters;
        public long providedValues;
        public int metadataProperties;
        public boolean metadataExactMatch;
        public int sourceHtmlNodes;
        public int htmlObjects;
        public int canonicalObjects;
        public int sourceInputControls;
        public int canonicalInputControls;
        public int comments;
        public int relationships;
        public int enrichmentWarnings;
        public List<String> warnings = new ArrayList<>();
        public List<String> errors = new ArrayList<>();

        @JsonIgnore
        public Set<String> cmsIds = new LinkedHashSet<>();
    }

    public static final class ArtifactSnapshot {
        public String title;
        public String artifactType;
        public String sourcePath;
        public String snapshotRelativePath;
        public long sizeBytes;
        public String sha256;
        public Map<String, String> parsedProperties = new TreeMap<>();
        public boolean json;
        public int entityKeyCount;
    }

    public static final class ResolutionCounts {
        public long resolved;
        public long unresolved;
    }

    public static final class UnresolvedReference {
        public String title;
        public String documentCode;
        public String ruleId;
        public String ruleInstanceId;
        public String ruleName;
        public int groupIndex;
        public int parameterIndex;
        public String parameterName;
        public String objectType;
        public String objectId;
        public String landlord;
        public String reason;
    }
}
