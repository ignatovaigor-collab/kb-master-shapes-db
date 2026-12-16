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

`RuleCatalogMatcher` | Matches extracted comments to catalog rules and records match confidence or an undetermined result. It loads the catalog file its caller gives it; it has no catalog of its own.

`MetadataSidecarResolver` | Resolves the expected metadata XML path for an HTML file.

`CanonicalModelSerializer` | Reads and writes the canonical document as JSON.

## HTML signals, matching and lookups

- **Signals read from annotated HTML** (`HtmlCanonicalEnricher`): table `id`, `data-table-update`, column count; row `id`, `data-row-type`, `-parent`, `-reset`, `-target-cell`, level class; cell `id` and `span.ref` cross-references; `input` and `select` controls (`data-signoff`, `data-target`, `data-drill-down`, options, `data-multiple`); `data-num-lvl`/`-seq`; `data-section-part-id`; the `script#section-annotation` array.
- **Matching HTML to the Word model:** tables are paired by the similarity of their header or first-row text (accepted from 0.3); rows and cells inside a matched table are paired by order. A table-count or row-count mismatch gives a warning. List numbering is matched to list items by position; section parts by text similarity (0.6). HTML ids are CMS UUIDs; the Word model has sequential ids.
- **HTML-only path** (`HtmlCanonicalExtractor`): the CMS UUIDs are the object ids, with the prefixes `tbl_`, `row_`, `cell_`, `p_`, `sec_`.
- **Rule matching** (`RuleCatalogMatcher`): exact name (1.0), comment-text keyword patterns (0.90), name prefix (0.95 or 0.85), then token overlap; for the token-overlap stage, Diagnostics comments are matched against Diagnostics rules only when such rules exist. A weak match gets the `Undetermined` sentinel (rule `UNDETERMINED`, category Pending Review) so an analyst can reclassify it.
- **Sidecar lookup** (`MetadataSidecarResolver`): `<file>.html.metadata.properties.xml` beside the HTML; if absent and an ancestor folder is named `Html`, the same relative path under a sibling `Metadata` folder. Without the fallback a split Html/Metadata package would enrich no metadata.

## Package relationships

Package | Direction and purpose

`model` | **Dependency.** Supplies `CanonicalDocument`, `Comment`, and other types that this package reads or populates.

`enrichment` | **Caller.** `HybridEnricher` selects the extraction path, applies enrichment, verifies the result, and writes the output.

`audit` | **Caller.** `CompletenessAuditor` uses `MetadataSidecarResolver` to locate the expected metadata XML path.

## Contracts and failure behavior

- Preserve the HTML ground-truth rules through extraction, enrichment, and JSON serialization. `HybridEnricher` checks that they match the source before publishing the output.
- Preserve the distinction between a matched catalog rule and an `UNDETERMINED` result.
- The sidecar resolver never returns `null`: when no sidecar is found it returns the sibling path, so callers check that the file exists.
- `MetadataSidecarResolver` is also used inside this package, by the HTML extractor and enricher, to read the sidecar fields.
