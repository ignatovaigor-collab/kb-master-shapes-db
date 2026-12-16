package com.knowledgecoach.kb.inputprocessor.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Purpose: the {@code document} block of an enriched file: source file, CMS URIs and HTML sidecar properties.
 * Contract: the id and created_at are new on every run (they differ between builds of the same input).
 * Verification: PipelineSmokeTest, through the enriched file it writes.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DocumentMetadata {

    @JsonProperty("id")
    private String id;

    @JsonProperty("source_file")
    private String sourceFile;

    @JsonProperty("created_at")
    private String createdAt;

    // --- CMS/HTML-derived metadata (populated by HtmlCanonicalEnricher) ---

    /** Landlord URI: http://wolterskluwer.com/taakc/<uuid> — from .properties.xml apollo:dcterms_identifier */
    @JsonProperty("landlord_uri")
    private String landlordUri;

    @JsonProperty("form_uri")
    private String formUri;

    @JsonProperty("html_metadata_properties")
    private Map<String, String> htmlMetadataProperties;

    /** Path to the BA-annotated HTML file used for enrichment */
    @JsonProperty("html_source_file")
    private String htmlSourceFile;

    /** Timestamp when HTML enrichment was performed */
    @JsonProperty("html_enriched_at")
    private String htmlEnrichedAt;

    /** Section annotations from the <script id="section-annotation"> block: [[uuid, level], ...] */
    @JsonProperty("section_annotations")
    private List<List<String>> sectionAnnotations;

    public DocumentMetadata() {}

    public DocumentMetadata(String sourceFile) {
        this.id = "doc_" + UUID.randomUUID().toString().substring(0, 8);
        this.sourceFile = sourceFile;
        this.createdAt = Instant.now().toString();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getSourceFile() { return sourceFile; }
    public void setSourceFile(String sourceFile) { this.sourceFile = sourceFile; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getLandlordUri() { return landlordUri; }
    public void setLandlordUri(String landlordUri) { this.landlordUri = landlordUri; }

    public String getFormUri() { return formUri; }
    public void setFormUri(String formUri) { this.formUri = formUri; }

    public Map<String, String> getHtmlMetadataProperties() { return htmlMetadataProperties; }
    public void setHtmlMetadataProperties(Map<String, String> htmlMetadataProperties) {
        this.htmlMetadataProperties = htmlMetadataProperties;
    }

    public String getHtmlSourceFile() { return htmlSourceFile; }
    public void setHtmlSourceFile(String htmlSourceFile) { this.htmlSourceFile = htmlSourceFile; }

    public String getHtmlEnrichedAt() { return htmlEnrichedAt; }
    public void setHtmlEnrichedAt(String htmlEnrichedAt) { this.htmlEnrichedAt = htmlEnrichedAt; }

    public List<List<String>> getSectionAnnotations() { return sectionAnnotations; }
    public void setSectionAnnotations(List<List<String>> sectionAnnotations) { this.sectionAnnotations = sectionAnnotations; }
}

