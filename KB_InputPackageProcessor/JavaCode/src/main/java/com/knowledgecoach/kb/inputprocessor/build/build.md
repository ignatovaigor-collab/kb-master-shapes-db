Package `com.knowledgecoach.kb.inputprocessor.build`

## Purpose and scope
Combines the per-package outputs into one immutable build under `KB_OutputResults/staging/<buildId>` and runs the audit on it. The result has the layout the reference importer reads.

## Inputs, outputs, and flow

- **Input:** The processed packages (`<name>_output`) and a build ID.
- **Merge:** Combine the package source manifests into one `source_manifest.json` and the enrichment results into one `enrichment_manifest.json`, with counts and the source manifest SHA-256.
- **Enriched files:** Hard-link each package's `Enriched/` tree into the build, so a build costs no extra disk space. Copy is the fallback.
- **Audit:** Run `CompletenessAuditor`, which adds `source_snapshot/` and `validation/`.
- **Output:** `source_manifest.json`, `enrichment_manifest.json`, `Enriched/`, `source_snapshot/`, `validation/`.

## Class responsibilities

Class | What it owns

`BuildAssembler` | `assemble(layout, packages, buildId)`: validation of the inputs, manifest merge, linking, and the audit call.

## Package relationships

Package | Direction and purpose

`app` | **Caller and dependency.** `Main` calls it. It uses `Layout` for paths.

`inventory`, `enrichment` | **Dependencies.** Manifest types and their read and write methods.

`audit` | **Dependency.** Runs the completeness gate at the end.

`common` | **Dependency.** `refuseExisting`, `linkOrCopy`, `Hashing`.

## Contracts and failure behavior

- A build ID is immutable. An existing build folder is refused.
- Every package must have a complete inventory and complete enrichment, and titles must be unique. Otherwise it throws `IllegalStateException`.
- Merged enrichment counts must equal the merged source totals.
- Manifests keep absolute paths on purpose, because the importer verifies source files by absolute path.
- Hard links survive deleting or recreating a package output, so older builds keep working after `process --force`.
