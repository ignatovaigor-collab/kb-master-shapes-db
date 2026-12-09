# kb-master-shapes-db

Two Java tools that turn Knowledge Coach input packages into a reference database of table shapes, cell anchors, rule recipes and transfer bundles, and check that the result can be rebuilt with the same content.

## Modules

Module | What it does
--- | ---
[KB_InputPackageProcessor](KB_InputPackageProcessor/KB_InputPackageProcessor.md) | Reads the source packages (Word, annotated HTML, metadata) and produces one audited, immutable input build: manifests and one enriched JSON file per document. It writes no database.
[KB_Master_Shapes_Creator](KB_Master_Shapes_Creator/KB_Master_Shapes_Creator.md) | Reads that input build and fills a SQLite reference database. Stages: import, routing, templates (shapes and anchors), invariance, scope, recipes, bundles. Then it verifies a second rebuild, validates the build and checks that it is ready to publish. It never publishes.

```mermaid
flowchart LR
    A["KB_InputPackages"] --> B["KB_InputPackageProcessor"]
    B --> C["input build<br/>KB_OutputResults/staging/&lt;buildId&gt;"]
    C --> D["KB_Master_Shapes_Creator"]
    D --> E["kc_reference.db<br/>+ MASTER_SHAPES export"]
    E --> F["verify, validate,<br/>publish-check"]
```

The handoff between the modules is a folder: the shapes creator copies the input build into its own work folder and never changes the original.

## What is in this repository
Code, unit tests, the routing configuration, the optional lineage manifest, comparison tools, a small synthetic test fixture, and the two module notes. The processor jar bundles its own copy of the rule catalog.

Not included, because it is proprietary or too large:
- `KB_InputPackageProcessor/KB_InputPackages/`: the source documents.
- `KB_InputPackageProcessor/KB_OutputResults/`: processor outputs and builds.
- `KB_Master_Shapes_Creator/KB_Config/catalogs/`: the three rule catalog files the shapes creator requires.
- `KB_Master_Shapes_Creator/KB_Work/`: the generated database (about 3 GB) and work builds.
- `KB_Master_Shapes_Creator/baseline/`: counts from the old database, used for comparisons.

Without these the code builds and the unit tests run, but the full chain cannot. See "If the data is not in the repository" in each module note for the exact folders and files to supply.

## Quick start
Requirements: JDK 25, Maven, Python 3 for the tools. Developed and run on Windows with PowerShell. On Windows also run `git config core.longpaths true` before cloning, because some input paths are long.

```powershell
# build both jars
cd KB_InputPackageProcessor\JavaCode; mvn package; cd ..\..
cd KB_Master_Shapes_Creator\JavaCode; mvn package; cd ..\..

# 1. input build from the packages in KB_InputPackages (supply them first)
cd KB_InputPackageProcessor
java -jar JavaCode\target\kb-input-package-processor.jar all

# 2. reference database from that build
cd ..\KB_Master_Shapes_Creator
java -jar JavaCode\target\kb-master-shapes-creator.jar all --build-dir ..\KB_InputPackageProcessor\KB_OutputResults\staging\<buildId>
```

Options, the later stages (`verify`, `validate`, `publish-check`) and the comparison with an old database are described in the module notes.

## Tests
- `mvn test` in each `JavaCode` folder.
- `python -m unittest test_compare_tools` in `KB_Master_Shapes_Creator/tools`.

`.gitattributes` in each module keeps git from changing line endings in the data files, whose sha256 hashes are recorded in the manifests. Do not remove it.