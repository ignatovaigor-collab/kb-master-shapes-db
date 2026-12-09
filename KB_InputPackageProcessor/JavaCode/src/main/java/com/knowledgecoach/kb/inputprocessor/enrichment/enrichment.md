Package `com.knowledgecoach.kb.inputprocessor.enrichment`

## Purpose and scope
Step 1: turns each annotated document in a source inventory into an enriched canonical JSON file, and records what happened in `enrichment_manifest.json` and `enrichment_report.md`.

## Inputs, outputs, and flow

- **Input:** A complete source manifest from `inventory`.
- **Word and HTML pair (`PAIRED`):** Extract the Word file, match its comments against the rule catalog, then enrich with the HTML.
- **HTML-only (`HTML_ONLY_GROUND_TRUTH`):** Extract a canonical document from the HTML, then enrich.
- **Word-only:** Recorded as `SKIPPED`, because it has no human rule labels.
- **Output:** `Enriched/<Title>/<FAMILY>/<CODE>_enriched.json`, plus the manifest and report. Documents are written to `Enriched.building` and published as `Enriched` only when every document succeeded.

## Class responsibilities

Class | What it owns

`HybridEnricher` | Choosing the path per document, verifying source hashes, and the rule-identity checks. Also `write`, `read` and `renderReport` for the manifest, plus the nested `EnrichmentManifest` and `DocumentResult` types.

## Package relationships

Package | Direction and purpose

`inventory` | **Dependency.** Supplies the manifest, pairing status and artifact hashes.

`canonical` | **Dependency.** Extractors, the HTML enricher, the catalog matcher and the JSON serializer.

`model` | **Dependency.** `CanonicalDocument`.

`common` | **Dependency.** `DocumentCode`, `Files2`, `Hashing`.

`app`, `build`, `audit` | **Callers.** `PackageProcessor` runs it, `BuildAssembler` merges its manifests and `CompletenessAuditor` reads them.

## Contracts and failure behavior

- It refuses to run on an inventory that is not complete.
- The source file hash must still match the inventory. A changed file fails that document.
- The ground-truth rules must be identical to the HTML `script#rules` array in memory and again after serialization.
- Totals are checked against the inventory: documents, paired, HTML-only and rule counts.
- A failed document does not stop the run. It is recorded as `ERROR`, and the status becomes `ENRICHMENT_FAILED` without publishing `Enriched`.
- Existing `Enriched`, `Enriched.building` and manifest files are refused, so output is immutable.
