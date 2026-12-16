# KB_Master_Shapes_Creator

## Purpose and scope
Takes an input build from [KB_InputPackageProcessor](../KB_InputPackageProcessor/KB_InputPackageProcessor.md) and builds a reference database of its own: documents, rules and parameters, routes, table shapes, anchors, rule recipes and transfer bundles. It then checks that a second run gives the same database, validates the build, and checks that it is ready to publish.

It exists so that shapes can be regenerated and compared with the ones in the old `INHERITANCE_CORPUS\kc_inheritance.db`. The old database, its exports and the old code are only read or copied, never changed. Publishing is not part of this module: `publish-check` reports readiness and writes nothing to the database.

Reproducing the old results: on the same source corpus, every compared table of the old reference build (import through bundles, 129 validations) matches. Ignored values are listed under "Comparing with the old database".

## Pipeline

```mermaid
flowchart LR
    A["input build<br/>.../staging/{buildId}"] --> B["prepare<br/>work copy"]
    B --> C["import"]
    C --> D["lineage"]
    D --> E["routing"]
    E --> F["templates<br/>shapes + anchors"]
    F --> G["invariance"]
    G --> H["scope"]
    H --> I["recipes"]
    I --> J["bundles"]
    J --> K["verify<br/>second DB"]
    K --> L["validate"]
    L --> M["publish-check"]
```

`chain` runs import through bundles. `all` runs `prepare` and then `chain`. `verify`, `validate` and `publish-check` are run on their own.

Stage | Reads | Writes | Time on the real corpus
--- | --- | --- | ---
`prepare` | input build | work copy under `KB_Work\staging\<buildId>` | not timed
`init-db` | | empty database, schema migrations | not timed
`import` | manifests, enriched files, the shared rule catalog | documents, objects, controls, rules, parameters, comments | 267 s with `lineage`
`lineage` | reviewed lineage manifest (optional, skipped without it) | lineage edges | included above
`routing` | documents, `routing.json` | prefix routes, form routes, shared and AID memberships, `MASTER_SHAPES` routing export | 5 s
`templates` | routes, documents | shapes, shape sources, anchors, shape and anchor rules, `MASTER_SHAPES` export | about 2 min
`invariance` | shapes, rules | rule invariance and transfer eligibility | 8 s
`scope` | the shared rule catalog and the dependency inventory | scope eligibility, catalog reconciliation | 5 s
`recipes` | invariance, scope | rule recipes and their scope eligibility | 52 s
`bundles` | recipes | transfer bundles, components, scope | 29 s
`verify` | two databases with the same build ID | `deterministic_rebuild_manifest.json` | not timed
`validate` | everything above | validation rows, status `VALIDATING` (not active) | not timed
`publish-check` | database, approval file | readiness report only | not timed

The analysis stages after `templates` need rules in the build. A build with no rules stops at `invariance` with `invariance_scenario_shared_kbcr requires at least one case`.

## Copy to AWS Aurora (optional)
`SqliteToAuroraCopier` copies all data of the SQLite database into Aurora MySQL: every table, every build, with every key value unchanged because other rows reference them. It is not part of `chain` or `all`, and no `Main` command runs it yet.

Assumptions about Aurora: it holds empty tables with the same names and columns as SQLite, including `schema_version`. Nothing in this repository creates that schema, so whoever creates it must translate the SQLite definitions in `InheritanceMigrations.java` for MySQL:
- `TEXT` primary key and `UNIQUE` columns (such as `build_id`) need `VARCHAR`, because MySQL cannot index plain `TEXT` without a prefix length. Long text (`raw_*_json`, `evidence_json`, `displayed_text` and similar) needs `LONGTEXT`, because `TEXT` stops at 64 KB.
- `AUTOINCREMENT` becomes `AUTO_INCREMENT`, `REAL` becomes `DOUBLE`, and `WITHOUT ROWID` is dropped. The copier writes the key values explicitly, so no new keys are generated.
- The partial unique index `ux_ref_build_one_active` and the `DEFERRABLE INITIALLY DEFERRED` self-reference on `ref_document_object` have no MySQL form and need another way to be kept. `CHECK` constraints are enforced from MySQL 8.0.16; older Aurora versions ignore them.
- Timestamps are copied as text and come in two forms: `Instant.toString()` values such as `2026-12-08T20:59:03.123Z` and `CURRENT_TIMESTAMP` values such as `2026-12-08 20:59:03`. The target columns must accept both, which in practice means text columns.

Connection settings come from `KB_Config\AWS_Aurora.config`, a Java properties file with `jdbc.url`, `username` and `password`. It holds credentials and is listed in the module `.gitignore`. In a properties file `\`, `#`, `!` and `:` in a value need a leading backslash. The copier does not check TLS; it prints a warning when a MySQL URL lacks `sslMode=VERIFY_CA` or `VERIFY_IDENTITY`. Use `rewriteBatchedStatements=true` for speed, for example `jdbc:mysql://<cluster endpoint>:3306/<database>?sslMode=VERIFY_IDENTITY&rewriteBatchedStatements=true`.

```powershell
java -cp JavaCode\target\kb-master-shapes-creator.jar com.knowledgecoach.kb.shapes.SqliteToAuroraCopier --db KB_Work\kc_reference.db
```

Before copying, it opens SQLite read-only, checks it with `PRAGMA foreign_key_check` and refuses a non-empty Aurora table. The load then runs in one transaction with `FOREIGN_KEY_CHECKS` off (the data was verified in SQLite), compares row counts per table, and commits only after the last table. Any failure rolls everything back, and the original error is the one reported. Nobody else should write to the Aurora tables during the copy; the empty check is not a lock.

Not verified: the tests copy SQLite to SQLite, so the MySQL behaviour has never run. That covers the `FOREIGN_KEY_CHECKS` statement, value types, `max_allowed_packet` for the largest row, whether one transaction over the 3 GB database fits the Aurora undo space and time limits, and how long the SQLite foreign key check takes on that file.

## Folder layout

Path | Content
--- | ---
`JavaCode/` | Maven project, Java 25. Jar: `JavaCode\target\kb-master-shapes-creator.jar`.
`KB_Config/routing.json` | Titles and form-code prefixes (see "Adding a title").
`KB_Config/catalogs/` | `rule-metadata-dependency-inventory-3.json`, read by `scope`. The rule catalog is not kept here: `import` and `scope` read the shared `../KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json` (or `--catalog <file>`), the same file the processor and the assigner read. `Rule_Catalog.json` and `Expanded_Rule_Catalog.json` used to sit in this folder as old copies; they have been removed and nothing reads them, and `python ..\tools\check_rule_catalog.py` reports any copy that comes back.
`KB_Config/lineage/` | Reviewed lineage decisions of the 2025 source, kept only for parity with the old DB (see "Lineage").
`KB_Work/` | Default work folder: `kc_reference.db` and `staging/<buildId>/` with the work copy, reports and exports. The database and `Enriched/` are not tracked; the rest is (see "Git").
`tools/` | `snapshot_old_db.py` (counts from the old DB), `compare_dbs.py`, `compare_exports.py`, `test_compare_tools.py`.
`baseline/` | The old-DB counts and the results of each comparison checkpoint, as JSON.
`test_fixtures/fifth_title/` | Four synthetic HTML-only documents for a fifth title and a five-title `routing.json`.
`KB_Config/AWS_Aurora.config` | Aurora connection settings for `SqliteToAuroraCopier` (`jdbc.url`, `username`, `password`). Holds credentials, is not tracked, and is created by the developer (see "Copy to AWS Aurora").

## How to run
Run from this folder. Maven is only needed to rebuild the jar (`cd JavaCode; mvn package`).

```powershell
$jar = "JavaCode\target\kb-master-shapes-creator.jar"
$input = "..\KB_InputPackageProcessor\KB_OutputResults\staging\kb-20261208T205903Z"

# 1. prepare, import, routing, templates, invariance, scope, recipes, bundles
#    (add --lineage-manifest KB_Config\lineage\commercialtitle-2025-source-v1-lineage.json only to reproduce the old DB)
java -jar $jar all --build-dir $input

# 2. second database from the same input, then compare the two
java -jar $jar all --work KB_Work_rebuild --build-dir $input
java -jar $jar verify --rebuild-db KB_Work_rebuild\kc_reference.db

# 3. validate, then readiness
java -jar $jar validate
java -jar $jar publish-check --approval KB_Work\staging\kb-20261208T205903Z\validation\human_signoff_template.json
```

Option | Meaning
--- | ---
`--root <dir>` | Folder holding `KB_Config`. Default: the current folder or its parent.
`--catalog <file>` | The rule catalog for `import` and `scope`. Default: `../KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json` beside the root. Exit code 2 when the file is missing. The path, rule count and a short SHA-256 are printed.
`--work <dir>` | Work folder. Default: `<root>\KB_Work`.
`--db <file>` | Database. Default: `<work>\kc_reference.db`.
`--build-dir <dir>` | Input build folder, `.../staging/<buildId>` (`prepare`, `all`).
`--build <id>` | Build ID. Default: the only build in `<work>\staging`.
`--lineage-manifest <file>` | Optional reviewed lineage decisions. `lineage` is skipped without it. Only needed for parity with the old DB.
`--legacy-master-shapes <dir>` | Optional old `MASTER_SHAPES` folder; adds count comparison fields to the export.
`--rebuild-db <file>` | Second database for `verify`.
`--approval <file>` | Approval file for `publish-check`. A template with decision `PENDING` gives `publishable: false`.

Exit codes: 0 success, 1 stage failure, 2 usage error. A work build is never overwritten: `prepare` refuses an existing `staging\<buildId>`. Delete the work folder to start again.

## Adding a title
Add an entry to `KB_Config/routing.json` and, if the title shares KBCR forms, list it in `sharedKbcrTitles`. Prefixes are 2 to 5 capital letters without the dash and must be unique across titles.

```json
{ "title": "Synthetic", "nativePrefixes": ["SYN", "KBS"] }
```

Then add the package to `KB_InputPackages`, rerun KB_InputPackageProcessor `all` for a new build, and rerun this module. No code change is needed for routing. Routing expectations (route counts, memberships, KBCR groups) are derived from the config. `test_fixtures/fifth_title` is a worked example: with it the four existing titles keep all 752 shapes, 53,417 anchors and recipes, and three new shapes and 24 new anchors appear.

Limit: `scope` checks the catalog reconciliation against the build's own tables: its total must equal the historical rules missing from the catalog plus the catalog rules without history, and each part must match its own count (`ReferenceEligibilityScopeRefiner`). With the 49-rule catalog of the old corpus that was 8 rows (4 + 4); the number follows the catalog and the corpus, so a different catalog changes it without a code change. A rule that occurs in documents but is missing from the catalog can never be `TRANSFER_ELIGIBLE`. `scope` gives the same file as both main and expanded catalog, so `presentInExpandedCatalog` in the reconciliation evidence always equals `presentInMainCatalog`.

## Lineage
No stage here decides lineage. Preparation has no analyst, and the only automatic cross-title decision is the `KBCR` check in `routing`: the same code, description and rule profile with at least 0.80 table coverage gives `VERIFIED_SHARED`. AID forms always stay per title.

The lineage tables exist in the schema and the `lineage` stage can load reviewed decisions into them, but it runs only when `--lineage-manifest` is given. The one entry in `KB_Config/lineage` (Compilations `AID-201` as parent of `AID-202`) is a decision recorded in the old pipeline. Pass it only to reproduce the old DB. Without it the lineage tables stay empty, which is correct for a new corpus.

The shipped manifest holds one external edge and no internal edges. The `scope`, `recipes` and `bundles` stages count only confirmed internal edges (`ref_document_lineage_edge`). With one, `scope` skips its `scope_no_lineage_evidence_means_insufficient` validation and `recipes` stops because it requires that row. Internal lineage is therefore not supported by the chain as written.

The later analyst step that confirms the best matching document is outside this module. The Studio's runtime engine reads a `CONFIRMED` row from `ref_external_lineage_edge` for the chosen parent when one exists. Otherwise it records the analyst's decision for that run.

## Comparing with the old database

```powershell
python tools\compare_dbs.py ..\..\INHERITANCE_CORPUS\kc_inheritance.db commercialtitle-2025-source-v1 KB_Work\kc_reference.db kb-20261208T205903Z --groups routing,templates
python tools\compare_exports.py ..\..\MASTER_SHAPES KB_Work\staging\kb-20261208T205903Z\exports\MASTER_SHAPES
```

Groups: `schema`, `import`, `lineage` (only for a run made with `--lineage-manifest`), `routing`, `templates`, `invariance`, `scope`, `recipes`, `bundles`, `validations`. The old database is opened read-only. Values that are expected to differ and are ignored:

- build ID, timestamps, source and snapshot paths, and surrogate keys of the stage tables;
- `id`, `created_at` and `html_enriched_at` in `ref_document.raw_document_json`, because enriched files get new IDs on each run;
- `sha256`, `size_bytes` and `modified_at` of `ENRICHED` artifacts, and `absolutePath` and `modifiedAt` in `raw_metadata_json`;
- nine census validations that the old validator named differently; counts are equal.

Shape and anchor IDs need no masking. They are hashes of the structure and are identical in both databases.

`compare_exports.py` always ignores `buildId`, `generatedAt` and `legacyPath`, the last being the absolute work-folder path of the machine that ran the build. Between two builds of the same input all 41 export files are then identical.

## What was copied and changed
Stage classes are copies of `Word2HTML.inheritance` with the package changed to `com.knowledgecoach.kb.shapes`. They stay in one package because the migration, runtime-support and manifest-expectation helpers are package-private. The schema migrations and their checksums are unchanged.

- Hardcoded paths and defaults (`INHERITANCE_CORPUS`, `Word2HTML`, the source build ID) were removed. `--db` and the catalog paths are required.
- The importer takes the build folder from the manifest location and reads the three manifests through POJOs in `shapes.manifest`.
- Routing is driven by `routing.json`. Prefix order, evidence texts and the `routing_audit_kbcr_exclusions` check name are kept, so the output equals the old output.
- Fixed counts (2,663 occurrences, at least 45 catalog rules) became counts read from the database.
- The reproducibility verifier writes its manifest into the build's `validation` folder.
- Windows file locks (scanners) sometimes break a directory rename or delete. The routing and template builders retry the delete, and the input processor retries the rename.
- `{"generatedBy":"HybridReferenceCorpusEnricher"}` is kept as written in the old importer, for parity.

## Key rules
- Pre-existing folders are copied, not modified. The input build is copied by `prepare` (enriched files are hard-linked).
- Builds cover the whole corpus. A build ID is created once; a change gives a new build. The database does not enforce this: each stage rewrites its own tables while the build is `STAGING`, and only `PUBLISHED` and `SUPERSEDED` builds are refused by `requireMutableBuild`.
- Stage tools are never pointed at the old database.
- `--publish` is not exposed. Publishing stays a separate, human-approved step.
- Never edit an existing schema migration in `InheritanceMigrations.java`. Every database records the checksum of each migration it applied, so a changed migration makes all existing databases fail with "Migration checksum changed". Add a new migration at the end instead.

## Where to look

Symptom | Start with
--- | ---
Stage exits with 1 | Run again without filtering stderr; report in `KB_Work\staging\<buildId>\validation`
Rename or delete fails | A file scanner holds a folder; rerun the stage
`prepare` refuses | The work build already exists, or the folder name differs from `buildId` in the manifest
`routing` fails | `routing.json` does not match the documents (missing title, prefix or shared KBCR title)
`verify` reports mismatches | Compare the named table in both databases with `compare_dbs.py`
Shape or anchor counts differ from the old DB | `compare_dbs.py --groups templates`; check the source corpus is the same
`SqliteToAuroraCopier` refuses to copy | The message names the table: an Aurora table is not empty, or SQLite has a foreign key violation (`PRAGMA foreign_key_check`)

## Tests
`cd JavaCode; mvn test` runs the JUnit tests (routing config, prepare, CLI, the SQLite to Aurora copy between two SQLite files, and a small import, routing and templates chain that needs the processor jar and is skipped without it). `python -m unittest test_compare_tools` in `tools\` runs the comparer tests.

## Getting started from a clone
A clone has the code and the data but no jars and no database. The tracked builds under `KB_InputPackageProcessor\KB_OutputResults` and `KB_Work` are an archive: their manifests hold the absolute paths of the machine that made them, so they cannot be imported elsewhere. Make a new build instead.

Requirements: JDK 25, Maven, Python 3 for the tools, and about 8 GB of free disk (two databases of 3.2 GB for the rebuild check). On Windows run `git config core.longpaths true` before cloning and enable Windows long paths, because some input paths are long. `.gitattributes` stops git from changing line endings in the data, which would break the recorded hashes; do not remove it.

1. Build both jars: `cd KB_InputPackageProcessor\JavaCode; mvn package`, then the same in `KB_Master_Shapes_Creator\JavaCode`.
2. Make a new input build from the cloned documents. In `KB_InputPackageProcessor` run `java -jar JavaCode\target\kb-input-package-processor.jar all --force` and note the build ID it prints. `--force` is needed because the tracked outputs point to someone else's paths. It rewrites the tracked `KB_OutputResults\*_output` files, so `git status` shows them as modified. Do not commit them; `git restore KB_OutputResults` puts them back.
3. In this folder run the chain into new work folders (the names match the `KB_Work_*/` ignore rule):

```powershell
$jar = "JavaCode\target\kb-master-shapes-creator.jar"
$build = "..\KB_InputPackageProcessor\KB_OutputResults\staging\<new buildId>"
java -jar $jar all --work KB_Work_local --build-dir $build
java -jar $jar all --work KB_Work_local_rebuild --build-dir $build
java -jar $jar verify --work KB_Work_local --rebuild-db KB_Work_local_rebuild\kc_reference.db
java -jar $jar validate --work KB_Work_local
java -jar $jar publish-check --work KB_Work_local --approval KB_Work_local\staging\<new buildId>\validation\human_signoff_template.json
```

Use separate work folders. The tracked `KB_Work` already holds a build, and with two builds in one `staging` folder the stage commands need `--build`.

Checking the result: shape and anchor IDs are hashes of the structure, so they equal the tracked results; enriched files get new document IDs, so those differ. Compare the generated exports with the tracked ones:

```powershell
python tools\compare_exports.py KB_Work\staging\kb-20261208T205903Z\exports\MASTER_SHAPES KB_Work_local\staging\<new buildId>\exports\MASTER_SHAPES
```

The old-DB comparison (`compare_dbs.py`) needs `kc_inheritance.db`, which is not in git. The counts it was checked against are in `baseline\old_db_baseline.json` (752 shapes, 53,417 anchors).

## If the data is not in the repository
Some repositories (for example a personal test copy) leave out the proprietary data. The code then builds and the unit tests run, but the chain needs these inputs, which must be supplied separately and placed at exactly these paths:

```
KB_InputPackageProcessor\KB_InputPackages\CommercialTitle_<Title>_input\   (Html\, Metadata\, Word\ in each)
KB_Master_Shapes_Creator\KB_Config\catalogs\rule-metadata-dependency-inventory-3.json
```

The shared rule catalog, `KB_Rules_Assigner\KB_Config\catalogs\Rule_Catalog.json`, is tracked in this repository, so it comes with the clone.

- Without the shared catalog, `import` and `scope` stop with "Rule catalog not found", and `StageChainSmokeTest` is skipped. Without the dependency inventory, `scope` stops with "Missing config file".
- `KB_OutputResults` and `KB_Work` are created by the runs. `baseline\` is only a record for comparisons and is not needed to run.
- Then follow "Getting started from a clone" without `--force`, because there are no tracked outputs to replace.
- A clone does not carry the maintainer's local `.git\info\exclude`, so once the data is copied in, `git status` lists it as untracked and `git add .` would add it. Right after cloning, add these lines to `.git\info\exclude` in the repository root (the folder that holds both modules), and add files by name rather than with `.`:

```
KB_InputPackageProcessor/KB_InputPackages/
KB_InputPackageProcessor/KB_OutputResults/
KB_Master_Shapes_Creator/KB_Config/catalogs/
KB_Master_Shapes_Creator/KB_Work/
KB_Master_Shapes_Creator/baseline/
```

## Git
Tracked, about 13 MB in 297 files:
- code and tests (`JavaCode/src`, `pom.xml`), `KB_Config`, `tools`, `baseline`, `test_fixtures`, and this note;
- the results of the real build under `KB_Work/staging/<buildId>`: `exports/` (the generated `MASTER_SHAPES`), `source_snapshot/`, the manifests and reports, and `validation/` (completeness, rebuild and readiness reports).

Not tracked (`.gitignore` here):

| Path | Size | Reason |
| --- | --- | --- |
| `*.db`, `*.db-wal`, `*.db-shm` (`KB_Work/kc_reference.db`) | 3.2 GB | Over GitHub's 100 MB file limit, and over the Git LFS limit. |
| `KB_Work_*/` (`KB_Work_rebuild`, local runs) | 3.8 GB each | Extra work folders: the second copy for the `verify` check and runs made from a clone. |
| `KB_Work/staging/<buildId>/Enriched/` | 360 MB | Hard-linked copies of files tracked under `KB_InputPackageProcessor/KB_OutputResults`. |
| `KB_Work/staging/<buildId>/validation/incomplete_transfer_bundles.json` | 237 MB | A large diagnostic list that `bundles` regenerates. |
| `JavaCode/target/`, `__pycache__/` | | Build output. |

The database is regenerated from the tracked inputs: two runs on the same input gave the same content (33 tables, 2,193,150 rows, 0 mismatches), though not the same bytes. Keep a copy of `kc_reference.db` outside GitHub (an external drive or a storage bucket) if you need that exact build; its hash is checked by `publish-check`.
