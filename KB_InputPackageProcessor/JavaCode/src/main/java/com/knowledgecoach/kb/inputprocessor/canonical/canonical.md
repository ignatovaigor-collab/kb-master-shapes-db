Package `com.knowledgecoach.kb.inputprocessor.canonical`

## Purpose and scope
Converts Word and HTML source documents into a common `CanonicalDocument` representation. This lets the input-package pipeline produce the same JSON output format for a Word/HTML pair and an eligible HTML-only document. The `enrichment` package decides which extraction path to run.

## Inputs, outputs, and flow

- **Word and HTML pair:** Extract the Word document, match its comments against the rule catalog, then enrich the result with information from the HTML.
- **HTML-only document:** Extract a canonical document from the HTML, then run HTML enrichment.
- **Output:** The pipeline serializes the result as `<documentCode>_enriched.json`.

## Class responsibilities

Class | What it owns

`DocxExtractor` | Builds a `CanonicalDocument` from a `.docx` file.

`HtmlCanonicalExtractor` | Builds a `CanonicalDocument` from HTML for the HTML-only path.

`HtmlCanonicalEnricher` | Adds HTML-derived information to an existing canonical document and reports enrichment counts and warnings.

`RuleCatalogMatcher` | Matches extracted comments to catalog rules and records match confidence or an undetermined result.

`MetadataSidecarResolver` | Resolves the expected metadata XML path for an HTML file.

`CanonicalModelSerializer` | Reads and writes the canonical document as JSON.

## Package relationships

Package | Direction and purpose

`model` | **Dependency.** Supplies `CanonicalDocument`, `Comment`, and other types that this package reads or populates.

`enrichment` | **Caller.** `HybridEnricher` selects the extraction path, applies enrichment, verifies the result, and writes the output.

`audit` | **Caller.** `CompletenessAuditor` uses `MetadataSidecarResolver` to locate the expected metadata XML path.

## Contracts and failure behavior

- Preserve the HTML ground-truth rules through extraction, enrichment, and JSON serialization. `HybridEnricher` checks that they match the source before publishing the output.
- Preserve the distinction between a matched catalog rule and an `UNDETERMINED` result.
- The sidecar resolver can return `null` when it cannot derive a metadata path. A returned path identifies the expected location.
- `MetadataSidecarResolver` is also used inside this package, by the HTML extractor and enricher, to read the sidecar fields.
