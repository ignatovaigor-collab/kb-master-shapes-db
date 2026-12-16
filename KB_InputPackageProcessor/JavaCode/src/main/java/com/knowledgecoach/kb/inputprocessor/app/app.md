Package `com.knowledgecoach.kb.inputprocessor.app`

## Purpose and scope
Command-line entry point and folder layout. It turns `KB_InputPackages/<name>_input` folders into `KB_OutputResults/<name>_output` folders (steps 0 and 1), then asks `build` to combine them into one audited build (step 2).

## Inputs, outputs, and flow

- **`process`:** For each input package, run inventory and enrichment and write `KB_OutputResults/<name>_output`.
- **`build`:** Combine the processed packages into `KB_OutputResults/staging/<buildId>` and audit it. The default build ID is `kb-<UTC yyyyMMdd'T'HHmmss'Z'>`.
- **`all`:** `process`, then `build`. `build` runs only if every package succeeded.
- **Options:** `--root`, `--catalog`, `--package` (repeatable), `--build-id`, `--force`, `--verbose`, `--help`.
- **Rule catalog:** `process` and `all` read the rule catalog from `--catalog`, or from `KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json` beside the root. The processor keeps no catalog of its own. A missing file stops the run with exit code 2 before anything is written, and the console shows the catalog path, rule count and a short SHA-256.

## Class responsibilities

Class | What it owns

`Main` | Argument parsing, root-folder resolution (current folder, its parent, or `--root`), rule catalog resolution, console summary, exit codes (0 ok, 1 failure, 2 bad arguments).

`Layout` | The on-disk contract: input, output and build paths, package discovery, and the package-name-to-title rule (`CommercialTitle_Audit` becomes `Audit`).

`PackageProcessor` | Steps 0 and 1 for one package. Returns `DONE`, `SKIPPED` or `FAILED`. `isComplete` checks that both manifests report success.

## Package relationships

Package | Direction and purpose

`inventory` | **Dependency.** Step 0 for each package.

`enrichment` | **Dependency.** Step 1 for each package.

`build` | **Dependency.** `Main` calls `BuildAssembler`. `build` in turn uses `Layout`.

`audit` | **Dependency.** `Main` reads the audit result for the summary line.

`common` | **Dependency.** `Files2.deleteTreeInside` guards `--force`.

## Contracts and failure behavior

- Only folders ending in `_input` are packages. Two packages must not map to the same title.
- An existing output is never overwritten silently. A complete one is `SKIPPED`, an incomplete one is `FAILED`, and `--force` deletes only that package's output folder, which must sit inside `KB_OutputResults`.
- Without `--verbose`, console output from the legacy enricher is suppressed.
- Input folders are never modified.

## Tests
`LayoutTest` (discovery, title mapping), `PipelineSmokeTest` (process, skip and build end to end) and `MainCatalogTest` (the catalog option and its refusal).
