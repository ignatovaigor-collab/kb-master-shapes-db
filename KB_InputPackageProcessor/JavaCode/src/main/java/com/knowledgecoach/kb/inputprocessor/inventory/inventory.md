Package `com.knowledgecoach.kb.inputprocessor.inventory`

## Purpose and scope
Step 0: a read-only inventory of an input package. It records what is there, pairs Word with annotated HTML, and counts the human-authored rules. Its result, `source_manifest.json`, is the contract all later steps and the importer read.

## Inputs, outputs, and flow

- **Input:** A package folder with `Word`, `Html`, `Metadata`, `EntityAndRiskLists` and `GenSum` subfolders.
- **Scan:** Hash every file and group Word and HTML files by document code.
- **Pairing:** Mark each document as paired, HTML-only, Word-only without ground truth, or ambiguous.
- **Rules:** Count the entries in each HTML file's `script#rules` array.
- **Output:** `source_manifest.json` and `source_report.md` in the staging root.

## Class responsibilities

Class | What it owns

`SourceInventory` | `scan`, `finish` (totals, blocking issues, status), `write`, `read`, `renderReport`, and the manifest types (`Manifest`, `PackageEntry`, `DocumentEntry`, `Artifact`, `Totals`).

## Package relationships

Package | Direction and purpose

`common` | **Dependency.** `DocumentCode`, `Files2`, `Hashing`.

`app` | **Caller.** `PackageProcessor` scans one package at a time.

`enrichment`, `audit`, `build` | **Callers.** They read the manifest, and `BuildAssembler` merges several into one.

## Contracts and failure behavior

- Input packages are never modified.
- Blocking issues (a missing package, more than one Word or HTML file for a code, an HTML file with no `script#rules` array) set `SOURCE_INVENTORY_FAILED`. Later steps refuse a failed inventory.
- `write` refuses to overwrite an existing manifest.
- The manifest stores absolute paths, and hashes taken here are what later steps verify.

## Tests
`PipelineSmokeTest` covers pairing counts, Word-only classification and the missing-rules blocking issue.
