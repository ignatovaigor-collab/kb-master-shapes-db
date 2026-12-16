# KB_InputPackageProcessor

## Purpose and scope
Turns Knowledge Coach input packages (Word, annotated HTML, metadata, entity/risk lists) into one audited, immutable build that the reference importer can read. It is the file-producing part of the new knowledge-base route and does not write to any database. The DB import is a separate next step.

For commands and options, see [HowToRun.txt](HowToRun.txt).

## Pipeline

```mermaid
flowchart LR
    A["KB_InputPackages/{name}_input"] --> B["inventory<br/>step 0"]
    B --> C["enrichment<br/>step 1"]
    C --> D["KB_OutputResults/{name}_output"]
    D --> E["build<br/>merge + hard links"]
    E --> F["audit<br/>step 2"]
    F --> G["KB_OutputResults/staging/{buildId}"]
```

- **`process`** runs steps 0 and 1 for each package.
- **`build`** merges the package outputs and runs the completeness audit (step 2).
- **`all`** runs both.

## Folder layout

Path | Content
--- | ---
`KB_InputPackages/<name>_input` | Source documents. Never modified.
`KB_OutputResults/<name>_output` | `source_manifest.json`, `enrichment_manifest.json`, reports and `Enriched/` for one package.
`KB_OutputResults/staging/<buildId>` | The importer-facing build: `source_manifest.json`, `enrichment_manifest.json`, `Enriched/` (hard links), `source_snapshot/`, `validation/`.

## Packages
Source is under `JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/`. Each package has its own note.

Package | Role
--- | ---
[`app`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/app/app.md) | Command line, folder layout, per-package processing.
[`inventory`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/inventory/inventory.md) | Step 0: hash files, pair Word with HTML, count rules.
[`enrichment`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/enrichment/enrichment.md) | Step 1: produce `<code>_enriched.json` per document.
[`canonical`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/canonical/canonical.md) | Word and HTML extraction into the canonical document.
[`model`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/model/model.md) | Canonical document data types.
[`build`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/build/build.md) | Merge package outputs into one build.
[`audit`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/audit/audit.md) | Step 2: completeness gate and reference resolution.
[`common`](JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/common/common.md) | Shared file, hash and document-code helpers.

`app` sits on top and calls the steps. `common` and `model` sit at the bottom and depend on nothing else in the project. `build` also uses `app.Layout` for paths.

## Key rules

- Input packages are never modified.
- Outputs and builds are immutable. An existing folder or manifest is refused, never overwritten. `--force` only recreates a package output.
- Rules from the annotated HTML are preserved exactly through extraction, enrichment and serialization.
- Manifests keep absolute paths, because the importer verifies source files by absolute path.
- Enriched files in a build are hard links, so a build costs no extra disk space and survives recreating the package outputs.

## Where to look

Symptom | Start with
--- | ---
Blocking issue in the source inventory | `inventory`
Rule count mismatch or a failed document | `enrichment`, then `canonical`
Comment not matched to a catalog rule | `canonical` (`RuleCatalogMatcher`)
Unresolved reference or failed completeness gate | `audit` (`validation/` in the build)
Build refused or merged counts differ | `build`
Package not found or wrong title | `app` (`Layout`)

## Getting started from a clone
A clone has the source documents, the outputs and builds, and the code, but no jar. The tracked outputs and builds are an archive: their manifests hold the absolute paths of the machine that made them, so the importer cannot use them elsewhere. Make a new build from the cloned documents.

Requirements: JDK 25 and Maven. On Windows run `git config core.longpaths true` before cloning and enable Windows long paths, because some input paths are long. `.gitattributes` stops git from changing line endings in the data, which would break the sha256 hashes in the manifests; do not remove it.

```powershell
cd JavaCode; mvn package; cd ..
java -jar JavaCode\target\kb-input-package-processor.jar all --force
```

The rule catalog is read from `..\KB_Rules_Assigner\KB_Config\catalogs\Rule_Catalog.json`; pass `--catalog <file>` to use another path.

`--force` is needed because `process` skips a package whose output already reports success, and the tracked outputs point to someone else's paths. It recreates the `KB_OutputResults\*_output` folders, so `git status` shows them as modified. Do not commit them; `git restore KB_OutputResults` puts them back. The new build is `KB_OutputResults\staging\<buildId>`, and the tracked build stays beside it. Hand the new build to [KB_Master_Shapes_Creator](../KB_Master_Shapes_Creator/KB_Master_Shapes_Creator.md).

## If the data is not in the repository
Some repositories (for example a personal test copy) leave out the proprietary data. The code then builds, but the processor needs the source documents, which must be supplied separately:

```
KB_InputPackageProcessor\KB_InputPackages\CommercialTitle_<Title>_input\   (Html\, Metadata\, Word\ in each)
```

- `process` reads every `*_input` folder in `KB_InputPackages`. `KB_OutputResults` is created by the run.
- The processor does not read a catalog of its own. `process` and `all` read the shared `KB_Rules_Assigner\KB_Config\catalogs\Rule_Catalog.json` (or the file given with `--catalog`) and stop when it is missing, because Word comment matching fails without it. The file is tracked in this repository, so it comes with the clone. The old 49-rule copy that was bundled under `JavaCode\src\main\resources\reference` has been removed, so the jar carries no catalog; `python ..\tools\check_rule_catalog.py` reports any copy that comes back.
- Run `all` without `--force`, because there are no tracked outputs to replace.
- A clone does not carry the maintainer's local `.git\info\exclude`, so once the data is copied in, `git status` lists it as untracked and `git add .` would add it. Right after cloning, add the exclude lines listed in the [KB_Master_Shapes_Creator note](../KB_Master_Shapes_Creator/KB_Master_Shapes_Creator.md) to `.git\info\exclude` in the repository root, and add files by name rather than with `.`.

## Git
`.gitattributes` here marks the data folders as `-text`, so git never changes their line endings.
`.gitignore` here excludes only `JavaCode/target/`. The source documents in `KB_InputPackages/` and the outputs and builds in `KB_OutputResults/` are tracked, because they cannot be regenerated byte for byte (enriched files get new document IDs and timestamps on each run). Hard links are stored as ordinary files, and identical content is stored once by git. Manifests keep absolute paths, so a build taken from a clone is a data archive; make a new build on that machine to run the importer.
