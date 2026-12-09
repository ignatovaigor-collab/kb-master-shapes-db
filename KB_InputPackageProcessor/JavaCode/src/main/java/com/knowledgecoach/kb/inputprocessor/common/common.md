Package `com.knowledgecoach.kb.inputprocessor.common`

## Purpose and scope
Small shared helpers with no knowledge of the pipeline: the document-code rule, safe file operations, JSON configuration and file hashing. It depends on no other package in this project.

## Class responsibilities

Class | What it owns

`DocumentCode` | The single definition of a CMS document code (for example `AUD-100`, `KBCR-902A`). `of(Path)` reads it from the start of a file name. `family` returns the prefix before the dash, or `MISC`.

`Files2` | The shared `MAPPER` (indented JSON), `writeJsonAtomically`, `moveAtomically`, `refuseExisting`, `deleteTreeInside` and `linkOrCopy` (hard link, falling back to copy).

`Hashing` | `sha256(Path)`, used for the integrity checks between steps.

## Package relationships

Package | Direction and purpose

`app`, `inventory`, `enrichment`, `audit`, `build` | **Callers.** Every step uses these helpers.

## Contracts and failure behavior

- `DocumentCode` is the only place that defines the code pattern. Pairing of Word and HTML files and the output file names depend on it.
- `deleteTreeInside` refuses to delete the root itself or anything outside it. It is what makes `--force` safe.
- `Files2.MAPPER` settings define the JSON format of the manifests. Changing it changes every output file.
- `writeJsonAtomically` writes to a `.tmp` file and then moves it, so readers never see a partial file.

## Tests
`DocumentCodeTest` and `Files2Test`. `Hashing` is covered only through the pipeline smoke test.
