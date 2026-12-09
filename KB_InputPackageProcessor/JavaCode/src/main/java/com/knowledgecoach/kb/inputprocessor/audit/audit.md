Package `com.knowledgecoach.kb.inputprocessor.audit`

## Purpose and scope
Step 2: the completeness gate over the whole enriched corpus. It proves that the enriched output faithfully represents the source and that every cross-reference is either resolved or explicitly listed as unresolved.

## Inputs, outputs, and flow

- **Input:** The build's `source_manifest.json`, `enrichment_manifest.json` and `Enriched/`.
- **Snapshot:** Copy every metadata and entity/risk file into `source_snapshot/` and verify its hash.
- **Per-document checks:** Compare the enriched HTML-node snapshot with the source DOM, validate document metadata and canonical parents, and count rules and parameters.
- **Reference resolution:** Resolve every rule `providedValue.objectId` against a corpus-wide CMS identity index. Rules in one package can reference forms in another, so the audit is corpus-level.
- **Aggregate gate:** Compare corpus totals with the source and enrichment manifests.
- **Output:** `source_snapshot/` (including `metadata_catalog.json` and `entity_and_risk_catalog.json`) and `validation/` (`completeness_manifest.json`, `unresolved_references.json`, `completeness_report.md`).

## Class responsibilities

Class | What it owns

`CompletenessAuditor` | The whole step. `audit(sourceManifestPath)` returns an `AuditManifest` with the status (`COMPLETENESS_GATE_PASSED` or `COMPLETENESS_GATE_FAILED`), counts and error lists.

## Package relationships

Package | Direction and purpose

`inventory` | **Dependency.** Reads the source manifest and artifact hashes.

`enrichment` | **Dependency.** Reads the enrichment manifest and per-document results.

`canonical` | **Dependency.** `MetadataSidecarResolver` locates the expected metadata XML path.

`common` | **Dependency.** Hashing and atomic file helpers.

`build` | **Caller.** `BuildAssembler` runs the audit as the last step of a build.

`app` | **Caller.** `Main` prints the audit summary.

## Contracts and failure behavior

- Output is built in `completeness.building` and published with atomic moves. Existing `source_snapshot` or `validation` folders cause a refusal, so builds stay immutable.
- A reference outside the corpus is written to `unresolved_references.json`. It is a ledger entry, not a blocking error. Blocking errors fail the gate and throw.
- On failure the audit manifest and report are still written, under `completeness.building/validation`.
- Source files are checked by SHA-256 against the inventory. Input files are never modified.
