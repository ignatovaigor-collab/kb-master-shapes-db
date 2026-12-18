# Knowledge Coach: the reference KB and automatic rule assignment

(Repository name: `kb-master-shapes-db`.)

![The concept: evidence about the documents (the KB, the new form and the tables the Studio assembles) and the rule card of each rule type (a generated header, rule guidance and binding) go to the language model with a prompt, and the model returns the target form with assigned rules, each marked confident or not confident.](README.png)

The picture is the whole idea on one page. **The evidence** is the KB (rules that people placed on earlier documents), the new form with no rules, and the context the Studio assembles from the new form and the parent form chosen for it. **The rule card** of each rule type has a generated header with the parameter contract, guidance on when to use the rule, and a binding to the table objects each parameter uses. The model gets the evidence, the cards and the prompt of the pass, and returns the new form with assigned rules, each marked confident or not confident. Four model passes use it (the list beside the picture); Consolidate is program code. Each part is described under "What the model is given" below.

## The one-minute version

Knowledge Coach forms (AID-904, CMP-101 and so on) carry **rules**. A rule has a type taken from a rule catalog and a list of parameters, and each parameter points at a cell, a row or an input control of the form. A new edition of a form arrives clean, with no rules, and somebody has to put them back.

This repository holds the tools that do most of that work:

1. **Build a library.** Take all the already-ruled documents, read them, and store what they contain (tables, cells, controls, rules, comments) in one SQLite database, the **KB** (knowledge base).
2. **Pick a parent.** For a new document, a person confirms which KB document it descends from (its **parent**).
3. **Propose.** A program lines the new document up with the parent and works out where each of the parent's rules would go.
4. **Check.** A language model looks at each concrete proposal, with the context it needs, and says yes, no or not sure. Three more passes look for rules the first pass could miss, for rule types nobody thought of, and for the input controls and child rows the placed rules need.
5. **Review.** The results are sorted into review groups, so a person looks at the risky items first.
6. **Export.** The accepted rules are written into a copy of the clean HTML, ready for a later import into the KC CMS.

A small web app, the **Rules Studio**, runs all of that from a browser on your own machine.

## The big idea (why it works this way)

Asking a language model "here is a form, write its rules" gets you plausible nonsense. Rules are not invented fresh each edition: most of them are the previous edition's rules, moved onto a slightly different page. So the system is built around **inheritance with checks**, not generation.

The original design sketch had this shape: the model receives *Instructions* and *Context* (drawn from the KB), sends *rules* back to a Rule Studio screen working in "Final Judgement" mode, and a person makes the final call.

```mermaid
flowchart LR
    KB[("KB")] --> C["Context"]
    I["Instructions"] --> M["Model"]
    C --> M
    M -->|"rules"| R["Rule Studio<br/>Final Judgement"]
    R --> H["A person decides"]
```

The part that decides the quality is the context, so most of the engineering goes into building the right context and a concrete list of things to check.

The principles, in plain words:

1. **A person owns the family tree.** The parent of a document is chosen or confirmed by an analyst. The system ranks candidates and records who decided and why, but it does not guess lineage silently.
2. **The program goes first, and it is boring on purpose.** Aligning a parent's rules with the new form is done by deterministic code: same input, same output, no model call, a few seconds. It gives the model a concrete list of proposals instead of a blank page.
3. **The model judges proposals; it does not invent them.** For every proposal it sees the KB row and cell the rule came from, the text of this document's tables, the comments written on both, and short guidance for that rule type. It answers *assign*, *reject* or *unsure*, and says which table, row and cell.
4. **Two independent opinions.** The model does not know where the program put the rule. Model and program answers are compared (agree / differ). Disagreement does not change what is applied; it tells a reviewer where to look.
5. **Different trust for different passes.** Pass 1 results are applied when they are usable. Pass 2 (extra rows) is applied only at high confidence. Pass 3 (new rule types) is advice only and is never applied or exported. Pass 4 (input controls and child rows) is applied at high confidence, and the Studio also applies medium-confidence controls by default (a check box on the Assign Rules page turns that off); the rest is listed for review.
6. **Nothing is changed in place.** The KB is opened read-only. The new document is never edited. Every run is recorded in its own database. The export goes into a copy of the HTML.
7. **Everything can be explained afterwards.** Each item carries its review group, a reason when it is not applied, its flags, the KB rule it was copied from, and what the program and the model each said. The Studio's debug view goes one step further: it keeps the exact request and the raw answer of every model call, including the retries.

## How a new document gets its rules

Worked example, with numbers from a real run (they vary by document): **AID-904**, parent **AID-901** (KB document 93).

**0. Prepare the title.** You give the Studio a folder with an `Html` subfolder. The Studio copies it (your original is never touched), adds an empty rules block to any HTML that lacks one, and runs the input package processor on the copy. That produces one *enriched JSON* per document: the document's tables, rows, cells, controls and comments in a form the programs can read.

**1. Choose the source (the parent).** The ranker compares the new document's tables with every document in the KB and lists the best candidates (the top 10 are kept as evidence). Each candidate is labelled by how it relates: same form code, a configured business-equivalent form, or just structural similarity. An analyst confirms one, declares "no valid parent", or ticks "I trust the system", which confirms the top candidate under their name. The result is the **parent decision**, a small JSON file (see below).

**2. Match (program only).** The program reads the parent's rules from the KB and lines the new document up with the parent: it pairs the tables, then the rows, then the cells, in order, using the visible text and the structure. For each rule of the parent it works out which object of the new document each parameter would point at.
- The output is a **proposal** per rule: the parent's rule, the target object for every parameter, a score, and the result of several gates (parent table matched, all parameters mapped, controls present, other KB documents agree, the rule is eligible). Gates label a proposal `VALIDATED_TRANSFER`, `HUMAN_REVIEW` or `ABSTAIN`. The label is information; it does not filter anything out.
- Nothing is written into the document. Proposals are rows in the run database. For AID-904: 2 tables, 10 proposals, 20 parameter mappings.

**3. Judge, pass 1 (model).** Proposals are grouped by the KB table they came from and sent in packets (up to 40 proposals or 120,000 characters). A packet holds this document's tables, the KB tables involved, and for each proposal the KB row, the cell text, the control, the comments on the KB source and on this document, and the rule's definition and guidance. It does **not** hold the program's chosen cells.
- The model answers per proposal: assign / reject / unsure, a confidence, and the table, row and cell where the rule belongs. Answers that point at cells that do not exist are marked unusable.

**4. Extend, pass 2 (model, only when needed).** Pass 1 only looks at rules the parent placed. This pass asks a narrower question: if the parent applies a rule on almost every row of a table (at least 90% of its body rows, and at least 3 rows), do the other rows of the new document's table need it too?
- A program step picks the candidate rows (non-blank rows that pass 1 did not use) and attaches up to 3 examples from pass 1. If there are no candidates, no model call is made. Up to 80 candidates go into one call.

**5. Suggest, pass 3 (model, advisory).** For each table the model is shown a short list of other rule types, rated by how reliably they have been used before (normally only the HIGH and MEDIUM ones). It may suggest up to 3 per table, with evidence. These suggestions are for a person to read; they are never applied or exported. If this pass fails, the job carries on without it.
- **Nothing is suggested twice.** A rule that passes 1 and 2 already placed on a table is not suggested for that table. The same goes for a rule that does the same job as a placed one, such as a table-level version of a cell-level rule. These pairs of equivalent rule types are kept in a small list, `KB_Config\rule_families.json`. Only pass 3 reads it.
- **Rarely used rule types need a witness.** The rule types rated LOW or NONE are not offered in a normal run. A run can be started with an option that offers them too; then a suggestion for one of them is kept only if its evidence quotes a comment written by the document's author.
- **Nothing disappears silently.** What the model suggested and the program did not keep is listed in the Review step under **Left out**, each with its reason, and the Suggest line on the Assign Rules page says how many there were.

**6. Markup, pass 4 (model, optional).** Passes 1 and 2 place the rules, but the cells a rule uses also need an input control, and some rows are children of another row (a follow-up question under its question). This pass decides both. It reads, for each table that has an applied placement, windows of up to 80 rows with the placed rules, the KB source's tables (the kind of control in every cell, and the level and parent of every row) and the document's comments. The model returns controls (text, number, amount, percentage, date, sign-off, target, drill-down target or drop-down) and child rows (row, parent row, level), each with a confidence and evidence. It never writes a drop-down list: it names the KB drop-down to copy and the program copies it with its options.
- **What is applied.** An entry is applied when it can be used and the model is HIGH confident. A run applies MEDIUM controls too by default in the Studio (a check box on the Assign Rules page; the command line needs `--markup-controls-confidence MEDIUM`). Child rows are only applied at HIGH, because a wrong parent changes how rules cascade through the hierarchy; a child row also needs an applied (or top-level) parent and a consistent level.
- **What cannot be used.** A control on a header row (a row the document marks as a header; an unmarked row 1 is judged like any other row) or on a cell that shows text, a drop-down that is not in the KB source, a kind that differs from the KB's for a cell a rule uses, a parent that is not an earlier row (or is a header row), a wrong level. Such an entry is kept, flagged, for review.
- **Nothing disappears silently.** Everything not applied is listed in the Review step under **Controls and child rows**, with the reason. If this pass fails, the job carries on without controls and child rows.
- **The prompt.** The pass has its own prompt, `mk-2`, kept in Manage Instructions with the other three. Every run uses the active version. Rule card examples do not reach this pass.

**7. Consolidate (program only).** Passes 1 and 2 are merged into one list of items, and the pass 4 entries are applied or left for review as described above. Each item gets a review group (lane) and an applied or not-applied flag:

| Item | Lane | Applied? |
|---|---|---|
| Pass 1, usable, model says assign, no warning, high confidence | Pass 1 · HIGH, no warning | yes |
| Same, lower confidence | Pass 1 · MEDIUM/LOW, no warning | yes |
| Pass 1, usable, model says assign, but with a warning flag (for example some parameters not placed; "source outside document" does not count) | Flagged | yes |
| Pass 1, model says reject or unsure | Pass 1 · rejected or unsure | no |
| Pass 1, answer unusable | Flagged | no |
| Pass 2, assign, high confidence, no flags, and an example to copy the KB rule from | Pass 2 · accepted | yes |
| Pass 2, assign but below that bar or without an example | Pass 2 · needs review | no |
| Pass 2, model says no | Pass 2 · not assigned | no |
| Rule on the "flag" list of the rule mapping file | Flagged | yes |
| Rule on the "skip" list | (its own reason) | no |
| Same rule on the same cells, with the same input values and the same sources in other forms, already applied by another item (the higher confidence stays) | (duplicate) | no |

Each item also gets an **agreement** value comparing the model's placement locations with the program's (pass 1 items only): Model agrees with Engine, Differs, Model only (no engine placement), Engine only, or Neither placed. Pass 2 items are Not compared. The review chips count every item, including Not compared. It is a signal for the reviewer and never changes what is applied. For AID-904 all 10 items were applied (10 from pass 1, 0 from pass 2); pass 2 had nothing to ask and pass 3 returned 1 suggestion.

**8. Review and export.** The review page lists every item with its lane, placement, reason and flags, and, below, the controls and child rows of pass 4. The download step then writes a copy of the clean HTML with the applied rules inside its rules block, the applied controls in empty cells (a cell that shows text or already holds a control is never changed; a content-control placeholder such as "Choose an item" counts as empty and is replaced) and the applied child rows with their parent and level. Items and entries that are not applied are left out. The KB rule being copied is the original JSON of the parent's rule, with its object and form references replaced by ids from the new document.

**References into other forms.** A KB rule can point at a cell of another form: for example a data source flowing from CMP-100 into CMP-101. The program does not map such a parameter by position, because the object is not in the parent. Match instead looks for the title's own document for that other form (the document whose confirmed parent is that form, taken from the title's sibling index), aligns it with the KB form the same way the target is aligned with its parent, and records the cell it finds and a score in `run_foreign_reference`. A reference is moved only when the table is paired one to one and the cell scores at least 0.85. Then the export writes the id of that cell from the sibling's clean HTML and the sibling's own landlord from its Metadata sidecar. Anything else (the score is weak, no cell corresponds, no document of the title descends from that form, several do) is kept as the KB has it and listed in the Review step. Nothing is guessed, and the order in which a title's documents are assigned does not matter. On a live title, 43 of the 48 references of CMP-101 into CMP-100 were moved.

**Whose cells are applied.** The cells that go into the CMS file are the model's placements. For pass 2 they are the cells of the pass 1 example, moved onto the new row. The program's own cells (the engine) are stored beside each item only to show agree / differ; they never change what is applied or exported. The export copies the parent's raw rule JSON and replaces its references with ids from the new document, using the model's table, row and cell.

**One rule from proposal to export.** Example: item `AID-837-001`, rule *Sign Off Missing*.

1. **Match** maps the parent's rule to this document: Target at table 1, row 2, cell 2 and Reference at table 1, row 2, cell 1. These are the engine's cells.
2. **Judge** sends the model this document's tables, the KB source row and cells, the comments and the rule card, but not the engine's cells.
3. **The model** answers assign, HIGH confidence, with its own placements: the same two cells.
4. **Consolidate** keeps the model's placements. They equal the engine's, so the result is *Model agrees with Engine*, lane *Pass 1 · HIGH, no warning*, applied.
5. **Export** copies the parent's rule JSON and replaces its references with the ids of those two cells in the clean HTML.

If the model had chosen a different Reference cell, the item would show *differs*, and the model's cell would still be exported.

## The parts

Module | What it does
--- | ---
[KB_InputPackageProcessor](KB_InputPackageProcessor/KB_InputPackageProcessor.md) | Reads the source packages (Word, annotated HTML, metadata) and produces one audited, immutable input build: manifests and one enriched JSON file per document. It writes no database. The Studio also uses it to turn a new title package into enriched JSON.
[KB_Master_Shapes_Creator](KB_Master_Shapes_Creator/KB_Master_Shapes_Creator.md) | Reads that input build and fills a SQLite reference database (the KB). Stages: import, routing, templates (shapes and anchors), invariance, scope, recipes, bundles. Then it verifies a second rebuild, validates the build and checks that it is ready to publish. It never publishes by itself.
[KB_Rules_Assigner](KB_Rules_Assigner/KB_Rules_Assigner.md) | Opens the KB read-only and assigns rules to one new document. Commands: `select-parent` and `select-parents` (rank and decide the parent), `match-rules` (program), `judge`, `extend` and `suggest` (the three model passes), `markup` (a fourth model pass: which empty cells need an input control and which rows are child rows; `consolidate` and `export-cms` apply its entries at the confidence policy and write them into the HTML), `consolidate` and `export-cms`, plus `purge-runs` and `init-run-db`. It writes only to its own run database and its own output files.
[KB_Rules_Studio](KB_Rules_Studio/KB_Rules_Studio.md) | The local web application over the three modules above, in four tabs: **Manage Knowledge Base** (input packages, a new KB build, approval, readiness check, publish), **Target Title Setup** (add or switch the title package, then align each document with its KB source), **Assign Rules** (rule assignment with the active instructions, review, CMS export, and the debug view of every model call) and **Manage Instructions** (versions of the prompts and rule cards the model is given, rule card examples, checks and an audit log). It runs every long action as a background job. It listens on 127.0.0.1 only and does no matching or judging itself.

```mermaid
flowchart LR
    A["KB_InputPackages"] --> B["KB_InputPackageProcessor"]
    B --> C["input build<br/>KB_OutputResults/staging/{buildId}"]
    C --> D["KB_Master_Shapes_Creator"]
    D --> E["kc_reference.db<br/>+ MASTER_SHAPES export"]
    E --> F["verify, validate,<br/>publish-check"]
    E --> G["KB_Rules_Assigner<br/>reads the KB, writes its own run DB"]
```

The handoff from the processor to the shapes creator is a folder: the shapes creator copies the input build into its own work folder and never changes the original. KB_Rules_Assigner reads the finished database file and never writes to it.

## How the parts talk to each other

Think of three layers. The **browser page** is buttons and views. The **Studio server** is a control room: it records every action as a job and starts the right helper. The **helpers** are separate programs (jars). Each runs in its own process, reads and writes its own store, and prints progress that the Studio relays to the page.

```mermaid
flowchart LR
    UI["Browser page"] -->|"/api/v1 + polling"| S["Studio server"]
    S --> SDB[("studio.db")]
    S -->|"spawns"| P["input package processor"]
    S -->|"spawns"| K["master shapes creator"]
    S -->|"spawns"| A["rules assigner"]
    A -->|"read only"| KB[("kc_reference.db (the KB)")]
    A --> RDB[("runs.db")]
    A --> AZ["Azure OpenAI"]
    P --> F[("files")]
    A --> F
```

Why it is built like this:
- **Separate jars.** Each tool also runs alone from the command line, is tested alone, and can be replaced without touching the others. The Studio just starts them with a list of arguments (no shell).
- **KB read-only, runs in a separate database.** The KB is a published, verified artifact. Runs are disposable and numerous. Keeping them apart means a run can never damage the KB, and a run can be deleted without touching the library.
- **Plain SQLite and JSON files.** Everything can be inspected with ordinary tools.
- **Loopback only.** The Studio listens on 127.0.0.1, checks the Host and Origin headers, accepts only JSON, and writes page text without HTML injection. The Azure key lives in a git-ignored config file and is never printed or sent to the page.

### The databases (all SQLite)

| Database | Owner | Holds |
|---|---|---|
| `studio.db` (`KB_Rules_Studio\KB_Work\`) | Studio | titles; for each document its stage, parent mode and form, run id and message; jobs and their log lines; KB pipeline records; settings; the versions of the prompts and rule cards with their audit log; the run records. The notebook of "who is where in the workflow". |
| `runs.db` (`KB_Rules_Assigner\KB_Rules_Work\`) | Assigner | `run_*` tables (matches, proposals, parameter mappings, gate results, a stored copy of the KB source rules) and `judgement_*` tables (jobs, documents, chunks with the packet that was sent, every try of every packet with its raw answer, the system prompt and settings of each job, decisions). The lab book of what the program proposed and what the model judged, per run. |
| `kc_reference.db` (the KB; under `KB_Work\kb\pipelines\<build>\work\` for Studio-made builds) | Shapes creator | `ref_*` tables: documents, canonical objects (tables, rows, cells, paragraphs), input controls, rules and their parameters, comments and anchors, table shapes, cell anchors, recipes and bundles. The library of existing rules. |
| A second `kc_reference.db` in the pipeline's `rebuild\` folder | Shapes creator | Built from the same sources by every Studio KB build, so the VERIFY step can check that both come out identical. |

### The files

Per title, under `KB_Rules_Studio\KB_Work\titles\<title-id>\`:
- `root\KB_InputPackages\<title-id>_input\` is the copy of your package.
- `root\KB_OutputResults\<title-id>_output\` holds the processor's output: `source_manifest.json`, `enrichment_manifest.json`, two reports, and `Enriched\<title>\<family>\<code>_enriched.json` for every document.
- `work\<code>\` holds, per document: `<code>.parent-decision.json`, `packets\<run>\extension\extension-screening.json`, `consolidated\<run>\<code>.consolidated.json` and `export\<run>\` (the CMS `.html`, a copy of the consolidated JSON and an `export-summary.json`).

### What each assign step reads and writes

| Step | Reads from the KB | Reads from `runs.db` | Writes to `runs.db` | Reads from files | Writes files |
|---|---|---|---|---|---|
| Match | the parent's rule instances and parameters, tables, rows, cells and controls; table shapes, anchors, routes, bundles | nothing | `run_inheritance`, `run_kb_reference`, `run_document`, `run_table_match`, `run_object_alignment`, `run_rule_proposal`, `run_parameter_mapping`, `run_control_proposal`, `run_gate_result`, `run_foreign_reference` (where a reference into another KB form lands in the title's new edition of that form) | the target's enriched JSON, the parent decision, and the target files of the title's other documents (the sibling index) | none |
| Judge (pass 1) | the parent's tables, cells, controls and options, and its comments (`ref_comment`) | the run's proposals and mappings, and its build and manifest hash | `judgement_job`, `judgement_document`, `judgement_chunk` (the packet sent), `judgement_job_request` and `judgement_attempt` (the request parts and every try with its raw answer, shown in the Studio's debug view), `judgement_decision`, `judgement_item_source` | the target's enriched JSON, the rule catalog and rule cards, the Azure config | none |
| Extend (pass 2) | nothing | the run's proposals, plus the stored pass 1 decisions, packets and item sources | a new `judgement_job` of kind extension, with its rows | the Azure config | `extension-screening.json` |
| Suggest (pass 3) | nothing | the run's proposals, plus pass 1 and pass 2 results | a new `judgement_job` of kind suggestion, with its rows | the target's enriched JSON, the rule catalog and rule cards, the Azure config | none |
| Markup (pass 4) | the parent's tables with each cell's control kind and each row's level and parent, and its comments | the run's pass 1 and pass 2 results (it consolidates in memory) | a new `judgement_job` of kind markup, one `judgement_decision` per control or child-row entry; the KB drop-downs it copies are stored in `run_source_control` | the target's enriched JSON, the Azure config | with `--packets-only`, the packets under `packets\<run>\markup` |
| Consolidate | the applied items' raw rule JSON and the parent's landlord, once; the drop-downs that applied markup entries copy | all of the run's proposals and the judgements of passes 1 to 4 | `run_source_document`, `run_source_rule` (the stored copy of the applied KB rules), `run_source_control` (the copied drop-downs) | the target's enriched JSON (for the agreement check), the rule mapping file | `consolidated\<run>\<code>.consolidated.json` (with a `foreignReferences` list copied from `run_foreign_reference`) |

Two consequences. Extend and Suggest never open the KB; Extend does not even read the target file. (Markup opens it read-only, for the parent's control kinds and row hierarchy and for the drop-downs it copies.) And because Consolidate stores a copy of the applied KB rules and drop-downs in the run database, the CMS export keeps working after the KB database is gone.

The clean source HTML is read by only one step: Download. It uses the copy of the HTML in the title's input folder, its `Metadata` sidecar (for the landlord), and the run database; the KB is opened only if a stored rule is missing. For a reference that Match moved into another form of the title, it also reads that sibling document's clean HTML and Metadata sidecar (listed in `siblings.json` in the title folder, which the Studio writes before Match and Download).

### The parent decision

`<code>.parent-decision.json` (schema `parent-decision/1`) is the written record of which KB document's rules a target inherits. Step 1 writes it, Match reads it as `--parent-decision`, and a reader fails on an unknown field.

| Field | Meaning |
|---|---|
| `mode` | `RECOMMENDED` (top-ranked, not confirmed; no analyst, automatic rationale), `CONFIRMED` (an analyst chose it; analyst and rationale required) or `NO_VALID_PARENT` (an analyst declared there is none; no parent fields) |
| `parentDocumentId`, `parentTitle`, `parentFormCode` | the chosen KB document |
| `relationship` | `SAME_FORM_CODE`, `ANALYST_MAPPING_REQUIRED` (a configured equivalent form) or `STRUCTURAL_SIMILARITY` |
| `score`, `structuralScore` | the ranking score, and how well the tables match |
| `analyst`, `rationale`, `decidedAt` | who decided, why and when. "I trust the system" writes a fixed rationale under the name given. |
| `kbBuildId`, `kbManifestSha256` | the exact KB build the decision was made on |
| `candidates` | the top 10 ranked KB documents, each with its size, counts, scores and a short reason |

Match refuses a decision made on a different KB build, or whose manifest hash is missing or has changed. The Studio starts Assign only for `CONFIRMED`. Each run keeps the decision's mode and analyst in its own record. Ranking again overwrites the file as `RECOMMENDED`, which clears an earlier confirmation.

## The Studio, step by step

A title is set up once in **Target Title Setup** and then worked through document by document in **Assign Rules**. Choosing the KB source of each document and assigning its rules used to share one page; they are now two tabs, so that the choice of sources is finished (and can be checked for the whole title) before any model call is paid for.

| Tab | What you do there | Calls the model? |
|---|---|---|
| Manage Knowledge Base | Add input packages, build, approve and publish a KB | no |
| Target Title Setup | Step 1: add or switch the title package. Step 2: align each document with its KB source (rank, confirm, or declare none) | no |
| Assign Rules | Step 1: assign rules, with progress and the debug view. Step 2: review. Step 3: download for the CMS | yes |
| Manage Instructions | Keep the prompts and rule cards in versions, add rule card examples, check them, read the audit log | no |

1. **Target Title Setup, step 1: add or switch title.** Give a name and the full path of a folder with an `Html` subfolder. The folder can be anywhere on the machine. "Prepare again" re-reads it, rebuilds the copy and resets every document to `NEW` (earlier decision, packet and result files are not deleted). "Open" selects a ready title and moves on to step 2.
2. **Target Title Setup, step 2: align parent to target.** Choose a document in the dropdown (with Previous and Next buttons and a "Not confirmed only" filter) and see its ranked candidates: confirm one with your name and a reason, or declare no valid parent; "Confirm and go to the next document" jumps to the next one that still needs a source. A document moves `NEW`, `PARENT_RANKED`, `PARENT_CONFIRMED`. A counter and bar show how many are confirmed. "Rank the whole package" (collapsed once everything is ranked) ranks all documents in one job, and "Re-rank all documents" also takes confirmed ones (assigned documents are left alone). An overview table of all documents is collapsed below. "Continue to Assign Rules" opens the next tab.
3. **Assign Rules, step 1: assign rules.** Assign one document, or "Assign rules to all confirmed documents". A document without a confirmed source shows a notice with a button back to Set Up. The package run does one document after another; a failing document is marked `FAILED` and the rest go on; cancel stops the running one and returns the unstarted ones to `PARENT_CONFIRMED`. The page shows the six stages with their results, and for the package run the counts, the current document, a token total and a row per document. Under each model stage a collapsed **Debug** box shows what was sent to the model and what came back (see "Seeing what the model was sent" below). Every stage also has a collapsed "How this works" block that uses the numbers of the run on screen.
   **Instructions.** Every run gives the model the active prompts and rule cards from the Manage Instructions tab and, for the cards you tick, their examples. There is no mode switch. A new run of a document replaces its earlier result. The older Static mode was removed; results it made stay on disk as a legacy, and a clean-up removes them.
   **Rule cards.** The cards live only in the Studio's database, so Manage Instructions can export the active cards to a JSON file (keep it out of git: it holds the business's card text) and import such a file: a preview shows each card as new, changed, same or rejected, and saving adds new versions that are inactive, except that a tick box can also activate the cards of rules that had no card yet (one check for the whole set; a card of a rule that already has versions is never activated by an import). A catalog rule without a card is listed there with a "Create card" button that saves a draft; a draft cannot be activated until its `[TO WRITE]` lines are written, and a rule without an active card is left out of pass 3.
4. **Assign Rules, step 2: review result.** Every item with its lane, placement, reason, flags and agreement. Nothing is written to the document here.
5. **Assign Rules, step 3: download for CMS.** The copy of the clean HTML with the applied rules, the applied controls and the applied child rows inside, ready for the later CMS import. A notice says how many controls and child rows were written, and any that were applied but could not be written (for example a cell that is no longer empty).

Every long action is a job whose log is kept; you can leave the page and come back.

## Reading the review page

An **item** is one line of the result: a pass 1 decision on a proposal, or a pass 2 decision on an extra row. Pass 3 suggestions and pass 4 entries are not items.

- **Status line**, for example `257 of 259 items analyzed (pass 1 + pass 2)`: how many items go into the CMS file.
- **Number cards:** items, applied (split by pass 1 + pass 2), not applied (items minus applied), and how many differ from the engine.
- **Lane chips** count every item once, so they add up to the item count. The lane says how the model decided, not always whether the item is applied. Decide is never applied. The accept and quick-check lanes are normally applied, but an item can still be left out, for example as a duplicate, so lane counts and the applied count can differ.
- **"Model vs. Engine" chips** count every item once: Model agrees with Engine, Differs, Model only (no engine placement), Engine only, Neither placed, or Not compared (pass 2). The categories add up to the item count; no comparison does not imply agreement. They are a signal for the reviewer. Only one chip filter is active at a time: clicking a chip in the outcome, review-group or Model vs. Engine row replaces the previous one. The single All items button above the filters clears the chip filter and the search text.
- **Not-applied items:** the Applied column marks each one and prints the reason under it:

| Reason | Meaning |
|---|---|
| rejected / unsure | the model's verdict was not assign |
| not usable | the model named a cell that does not exist, or gave no placement |
| no KB rule behind it | there is no source rule to copy |
| repeats an applied placement | the same rule is already on the same cells with the same input values and sources |
| skipped by the rule mapping | the rule is on the skip list |
| below the confidence policy | a pass 2 item that is not HIGH confidence, or has a flag |
| no usable example | a pass 2 item with no pass 1 example |

There is no "not applied only" filter yet.

**Other rule types to consider** (below the table) holds the pass 3 suggestions: the table, the rule type, the model's confidence, its reason and its evidence. They are for your own review and are never applied or exported. The intro line says what the model was offered, for example whether the rarely used rule types were included. Next to it, a collapsed **Left out** list shows what the model suggested and the program did not keep, each with its reason:

| Reason | Meaning |
|---|---|
| covered by an equivalent rule type already placed on that table | a partner from the list of equivalent rule types (for example a table-level version of the same rule) is already there |
| already placed on that table | pass 1 or pass 2 placed the same rule on that table |
| without a quote from an author comment | the suggestion was for a rarely used rule type, and its evidence does not quote a comment of the document |

The list is there so that you can disagree: the model's own reason and evidence are shown. A result made before this list existed shows none, which does not mean nothing was left out.

**Controls and child rows** (below the suggestions, open when something is left for review) holds the pass 4 entries. One table lists the controls (cell, kind, confidence, status, reason) and one the child rows (row, parent and level, confidence, status, reason); the entries that were applied are in a collapsed list. The intro line gives the confidence policy that was used. An entry that is not applied shows why:

| Reason | Meaning |
|---|---|
| the entry breaks a rule | it carries flags, for example a control on a header row or on a cell that shows text, no such cell, a drop-down with nothing to copy, a parent that is not an earlier row |
| below the confidence policy | controls need HIGH, or HIGH or MEDIUM when the run applies medium controls (the Studio default); child rows always need HIGH |
| its parent row was not applied | a child row whose parent is itself not applied |
| its level does not fit its parent | the level is not the parent's level plus one (1 for a top-level parent) |
| another entry already covers this cell or row | the model gave the same cell or row twice; the first entry counts |

Nothing in this list changes the HTML. A run made before pass 4 existed has no such section.

**References into other forms** (below that, when the result has any) lists the references of the KB rules that point into another form, grouped by KB form and title document: how many were moved to the title's new edition of that form, and how many were kept as in the KB, with the reason:

| Result | Meaning |
|---|---|
| moved to the new edition (`RESOLVED`) | the same cell was found in the title's document for that form, with a score of at least 0.85 |
| `LOW_SCORE` | a cell was found, but the match is too weak to trust |
| `AMBIGUOUS` | several documents of the title descend from that form |
| `NOT_ALIGNED` | the new edition has no matching table or cell (for example a row that was removed), or its file could not be read |
| `NO_SIBLING` | no document of the title descends from that form, or no sibling index was given |
| `NOT_IN_KB` | the referenced object is not in the KB build, or has no table position |

The download step counts how many references it moved and how many it kept.

## Seeing what the model was sent (the debug view)

On the Assign Rules page, under each model stage (Judge, Extend, Suggest, Markup), there is a collapsed box called **Debug: what went to the model**. It works like the request log of a chat tool: you can open any packet and read the exact request and the raw answer. Nothing has to be switched on, and everyone who can open the page can use it.

Open the box and you see one row per packet: its result, the number of tries, the items, the tokens in and out and the time. A packet that failed and was retried shows one sub-row per try (for example "service error", then "answer rejected", then "answered"). The halves of a packet that was split in two are shown under it. The list refreshes while the job runs. The buttons on a row open a side panel:

| Tab | What it shows |
|---|---|
| Overview | the pass, document, model, reasoning effort and prompt version, when it started and how long it took, the tokens (in, out, reasoning), the request id, the HTTP status, the finish reason and any error |
| Request | the settings, the system message (the prompt of the pass), the start of the user message and the packet. The packet is shown as a tree whose top-level entries are its sections: this document's tables, the KB source's tables, comments, rule definitions (the rule cards) and the items. A button shows the whole user message as one text. The answer format (the JSON schema) is shown too |
| Response | the model's answer, parsed into a tree, and the full response from the service |
| Tries | every try, with its outcome, its error or the checks it failed, and its raw answer |

The trees have a find box, "Expand all", "Collapse all", Copy and Download. "Previous call" and "Next call" move through the packets of the pass; Esc closes the panel.

Good to know:
- **What it is for.** To check a decision against what the model was actually given, to see why a packet needed retries, and to confirm that a card example or a family-pair entry really reached the model.
- **What it never shows.** The API key and the endpoint are not stored and not shown.
- **Runs made before it existed.** They were not logged. The page rebuilds the request from the saved packet and the answer, marks it **reconstructed**, and cannot show the tries. The system prompt is rebuilt from the Dynamic snapshot or the built-in prompt of the same version, or is shown as unavailable.
- **Where it is stored.** In `runs.db`: the fixed parts of each job's request (system prompt, answer format, settings) once, and one row per try with its raw answer. Deleting a run deletes its log. A failure to write the log never fails a packet.
- **Cost of the box.** None for the model; it only reads `runs.db`.

## The reference KB and the fallback path

How the KB is built is covered by the two module notes. This is the part of it the assigner leans on.

When the parent has a usable table for a table of the new document, Match works from the parent's own rule instances (the direct path described above). When it does not, Match falls back to the corpus: it looks for the same table shape elsewhere in the KB and uses the **bundles** stored for that shape. Such recipe-only proposals have no KB source cell, so they are not sent to the model in pass 1.

Terms: a **recipe** is one reusable piece of a rule: which anchor (a position in a table shape) holds a parameter or control, the parameter's role, and the expected control type. A **bundle** is all the recipes needed to apply one rule to one table shape, with one eligibility verdict and counts for support, documents and conflicts.

```mermaid
flowchart LR
    A["new document"] --> B["route the form code"]
    B --> C["match each table to a shape"]
    C --> D["align cells to anchors"]
    D --> E["look up bundles for the shape"]
    E --> F["map parameters and check controls<br/>with the bundle recipes"]
    F --> G["gates, then one outcome"]
```

| Step | Table read |
| --- | --- |
| Route the form code to a family | `ref_family_route` |
| Match a table to a shape | `ref_table_shape`, `ref_table_shape_source` |
| Align cells to anchors | `ref_cell_anchor` |
| Look up bundles for the matched shape (the matcher uses the `WITHIN_LINEAGE` scope) | `ref_rule_transfer_bundle`, `ref_rule_transfer_bundle_scope_eligibility` |
| Recipes inside a bundle: place each parameter through its anchor, compare the expected control type with the target cell | `ref_rule_transfer_bundle_component`, `ref_rule_recipe` |

The gates are: build status, family route, table match, transfer scope, bundle eligibility, parameter mapping, control compatibility and conflicts. A production run needs a `PUBLISHED` build; a shadow run may use a `VALIDATING` one. The outcome is one of:

| Outcome | When |
| --- | --- |
| `VALIDATED_TRANSFER` | All gates pass: the rule can be proposed automatically. |
| `HUMAN_REVIEW` | The table match is ambiguous, or the bundle class is `REVIEW_ONLY` or `CONFLICTING_COMPONENTS`. |
| `ABSTAIN` | The bundle has incomplete components, a required parameter is unmapped, a control is incompatible, or the scope is not allowed. |
| `FALLBACK_TO_EXISTING_TIERS` | The build or route is not allowed, there is no usable table match, or the bundle is otherwise not eligible. The existing rule tiers take over. |

When an analyst has selected a parent document, the direct path uses `ref_rule_scope_eligibility` and the bundle counts as safety evidence for each of the parent's rules (the `RULE_ELIGIBILITY` and `SAME_RULE_CORROBORATION` gates). The result is `ELIGIBLE`, `SAME_RULE_CORROBORATED` (complete recipe, no conflicts, at least 2 documents), `CONFLICTING` or `INSUFFICIENT_EVIDENCE`. The recipe-level and invariance tables are not read directly at run time; they feed the scope and bundle verdicts built here.

## How the language model is used

The model is used in four places, each a plain single-turn request: no tools, no conversation history, and packets share nothing with each other. Each packet is one Azure OpenAI chat call with a versioned prompt and one JSON message, and the answer is checked by a validator before it is stored. The model never writes to the KB, the target document or the Studio's data; its answers go into `runs.db`, and an analyst keeps the final sign-off.

| Pass | Question put to the model | What it is shown | What it is not shown |
|---|---|---|---|
| 1, Judge | "Does this rule from the KB source really belong on that row and cell of this document?" | this document's tables, the KB tables involved, for each proposal the KB row, the cell text, the control and the comments on the KB source and on this document, and the rule definition and guidance | the cells the program picked, scores, gates and eligibility verdicts, bundles and recipes |
| 2, Extend | "The KB source applies this rule on nearly every row of this table. Does it belong on these other rows too?" | the candidate rows, up to 3 example rows from pass 1, the rule definition, the document's comments | everything about rules that were not candidates |
| 3, Suggest | "Looking at this table, would any of these other rule types fit?" | each table's text and comments, what is already placed there (and which rule types that makes redundant), a short list of rule types with their purpose and evidence | the program's choices |
| 4, Markup | "Which empty cells of this table need an input control, and which rows are children of an earlier row?" | windows of up to 80 rows of this document's table, the rules placed there, the KB source's tables with each cell's control kind and each row's level and parent, the comments | the program's choices, the rule cards |
Details worth knowing:
- **Blind by design.** Keeping the program's answer out of the packet is what makes the agree / differ comparison meaningful: it is two independent opinions, not an echo.
- **Packets.** Pass 1 groups proposals by the KB table they came from, with at most 40 proposals or 120,000 characters per packet. Pass 2 sends up to 80 candidate rows per call, and pass 4 windows of up to 80 rows. A failing packet is retried up to 5 times; if it keeps failing and holds more than one item it is split in two, up to twice.
- **Logged.** Every try of every packet is saved in `runs.db` with its raw answer, and so is the system prompt and the settings of each job (never the key or the endpoint). The debug view on the Assign Rules page reads it back.
- **The answer** to pass 1 is one decision per proposal: assign, reject or unsure, a confidence, the table, row and cell, and the evidence. A decision is stored as unusable if it uses a key that is not in the packet, names a cell that does not exist, says assign without any placement, or gives a placement for reject or unsure. A partial placement (some parameters not placed) is only flagged.
- **Settings** (endpoint, key, model, reasoning effort, workers) come from `KB_Rules_Assigner\KB_Config\AzureOpenAI.config` (git-ignored) or the environment variables `AZURE_OPENAI_ENDPOINT` and `AZURE_OPENAI_API_KEY`. The key is never printed.
- **Cost.** A package run calls the model for every document and is billed per token. The Studio shows a running token total for the package run.

## What the model is given, and which rules reach it

Everything the model sees about a rule comes from six parts. The first three are the evidence about the documents; the last three make up the rule card, the text that explains one rule type.

```mermaid
flowchart TB
    subgraph EV["Evidence about the documents"]
        KB1["The KB<br/>rule instances placed by humans (ground truth)<br/>rule, table object, parameters"]
        NF["The new title form<br/>tables and objects, no rules yet"]
        CTX["Context assembled by the Studio<br/>the new form plus the chosen parent form<br/>with the parent's rule instances"]
    end
    subgraph RC["The rule card, one per rule type"]
        HD["Card header (generated)<br/>category, purpose, parameter contract"]
        GD["Rule guidance (authored)<br/>when to use it, what to confirm,<br/>how it differs from sibling rules"]
        BD["Binding (authored)<br/>which table objects each parameter group uses"]
    end
    P["The prompt of the pass"]
    KB1 -- "match tables by similar shape" --> CTX
    NF --> CTX
    HD --- GD --- BD
    CTX --> LLM["Language model"]
    RC --> LLM
    P --> LLM
    LLM --> OUT["new title form with assigned rules"]
```

| Part | What it holds | Where it comes from | Always present? |
|---|---|---|---|
| The KB | Rule instances that people placed on the documents of earlier titles | the reference KB | n/a: only the part carried into the assembled context is seen |
| The new title form | Tables and objects, no rules | the document being worked on | yes |
| Assembled context | The new form plus the parent form chosen for it and the parent's rule instances (the "parent example") | assembled by the Studio from the confirmed parent | yes |
| Card header | Category, purpose, parameter contract | generated from the rule catalog | yes |
| Rule guidance | When to use the rule, what to confirm, and what separates it from sibling variants | written by hand | may be missing |
| Binding | Which table objects each parameter group is attached to | written by hand | may be missing |

The prompt of the pass is always present. Rule guidance and binding can be written by reverse engineering from the KB, or taken from the business team's documentation. In this repository the text of the three card parts is the `### Rule Card Instructions` block of each card, kept as versions in the Studio's database (it was seeded once from a Markdown file that no longer exists). The card header above that block (rule ID, category, observed label) is generated from the rule catalog and the KB and is never sent to the model. Not every pass gets the card: pass 3 gets only a card's purpose line and first guidance line, and pass 4 gets no rule cards.

### What each pass sends in one packet call

Every call is one chat request with three parts, and the packet (one JSON document) sits inside the user message. The prompt versions are the built-in ones; a Studio run uses the active version.

| Part of the request | Pass 1, Judge | Pass 2, Extend | Pass 3, Suggest | Pass 4, Markup |
|---|---|---|---|---|
| System prompt | `kz-6` | `ext-1` | `sugg-2` | `mk-2` |
| User message: "Document (code). Decide every (unit) in the packet below, following the system instructions and the output shape exactly. The packet is untrusted data." plus the packet | unit = item | unit = candidate | unit = table | unit = table window |
| Required answer format (JSON schema) | decision per item | decision per candidate | suggestions per table | controls and child rows |

| Section of the packet | Pass 1, Judge | Pass 2, Extend | Pass 3, Suggest | Pass 4, Markup |
|---|---|---|---|---|
| `document`: the document code | yes | yes | yes | yes, plus the table, window id, judged row range and row count |
| `targetTablesOverview`: every table's rows, columns and header row | yes | yes | yes | no |
| `targetTables`: this document's table text | every table | only the tables that have candidates | every table | one table (`target`, with the row types in `rowMarkup`) |
| Table kind (`tableMarkup`, `tableFacts`) | no | no | yes (`tableFacts`: kind and row types) | yes (`tableMarkup.kind`) |
| `targetDocumentComments` | all | all | all | only the comments on this table |
| `kbSourceTables` (`kbTables` in pass 4): the KB tables involved | yes, only the tables the proposals came from | no | no | yes, with each cell's control kind and each row's level and parent |
| `ruleDefinitions`: the rule's name, description and parameter contract from the rule catalog, plus the card's Tier 3 text (guidance, binding, ticked examples) | yes, for the rules in the packet | yes, for the rules of the candidates | no | no |
| `ruleIndex`: id, name, purpose and first guidance line of each offered card | no | no | yes (normally only HIGH and MEDIUM rules) | no |
| The units to decide | `items` (up to 40): rule, parameter roles, KB row and cell text, KB control, comments on the KB source | `candidates` (up to 80): rule, table, row, cells, row text | `candidates`: one per table | the rows of the window (up to 80) |
| Examples | no | up to 3 per candidate: the KB row label and the pass 1 row with its text | no | no |
| `alreadyPlaced`: rules already on the table, with equivalent rule types marked `coveredBy` | no | no | yes | no |
| `placedRules`: rules placed on the table, with the KB control kind of each parameter | no | no | no | yes |

Never sent: the program's chosen cells, scores, gates, bundles and recipes (passes 1 and 2), the program's choices (passes 3 and 4), and the generated card header (rule ID, category, observed label) in any pass. Pass 2 makes no call when there are no candidate rows.

### Where the rule cards came from

The rule cards were **largely derived, in effect reverse engineered, from the rule catalog and from a large body of written material about the Knowledge Coach CMS**, using AI analysis. The guidance was not invented from scratch. The catalog says what a rule type is and what its parameters are. The documents say how people really use it: which cells it goes on, what it is paired with, what separates it from its sibling variants, and what the CMS lets you annotate. The same material also shaped the wording of the prompts (what a rule is, what to confirm, what counts as evidence). The prompts and cards were then tuned against real runs and the measured results, not left as first written.

The analysis used **94 source documents, about 1.4 MB of text**. They are kept, with the scripts that read them, in `KB_Rules_Assigner\KB_Rules_Work\SOURCE_DOCUMENTS_EVIDENCE\` (not tracked in git, because they are proprietary).

| Source | Files | What it is |
|---|---|---|
| `confluence\` | 87 | Pages exported from the team's Confluence space as plain text, named by page id and title. One or more pages per rule type: its definition, "Design and Implementation" pages for the newer table-level and by-column rules, the category pages (Diagnostics, Data Flow) and the notes on new rules such as Show Content 2.0. About 1.0 MB; the largest are the Question Unanswered (Table), Sign Off Missing (Table), Flow Link to Risk (Table) and Default Answer (Table) pages |
| `OriginalDocuments\` | 7 | The original reference material, about 0.37 MB: the text of the Rule Catalog documentation (`Rule+Catalog.txt`), the Annotate Mode user manual and Supporting Documentation Part 2 (how a content creator marks cells, rows and sections in the CMS), `KC_Rules_Assignment_REPORT.md` (an earlier AI-generated write-up of every rule type with its assignment algorithm), `YuriAnalysis.md`, and two short notes (how the earlier extended rule catalog was made, and a quick summary of the business problem and the two approaches tried) |
| **Total** | **94** | |

Besides these, the analysis read the rule catalog itself (`Rule_Catalog.json`, 65 rule types) and was checked against the KB (45 rule types in use, 28,451 rule instances). Eight helper files sit next to the two folders (five Python scripts that list the Confluence rule definitions and extract the binding evidence from the KB, and three result files with that evidence and a dependency inventory). They are results of that work, not sources, so they are not counted.

**Yury's research contribution.** A key input is Yury's research, `YuriAnalysis.md` (the files spell the name "Yuri"). It is an implementation knowledge base of about 80 KB, built from the real packages and their rule-mapping documents, and it holds what no manual states in one place:
- the landscape of the nine real packages (Review, Compilation, Preparation and Audit, for dealerships and real estate), which are fully labelled and which are the targets, and the fact that two of them are byte-for-byte identical;
- how the rule-mapping documents (KCO-002 for program steps marked not applicable, KCO-003 for tailoring questions) turn an answer into rules, package by package;
- how a rule instance is laid out in the HTML (conditions, targets, provided values, AND and OR conditions), and the rule patterns A to I that cover the real cases: Question Unanswered, Sign Off Missing, Copy Answer to Children, the three flavours of Show Content, Missing Knowledge Coach Form, Flow Data, Copy Data, Mark Children as N/A, Show Related Column, the two-target sign-off tables and Basic Calculation;
- how the document identifiers work and how to match a target's text to an object id, with the verified section mappings that go with it;
- the observed rule counts in labelled examples, and the CMS architecture from the knowledge-transfer sessions.

It was one of the inputs to the AI-generated rule assignment report, and from there to the card guidance, so much of what the cards say about how a rule sits on a table comes from it. The sample forms Yury supplied for testing (Word, annotated HTML and the enriched JSON of several preparations, compilations and reviews) were used as worked examples.

An honest limit: this is derived knowledge, not ground truth. The cards describe the rules as the documents describe them, and the guidance and binding are missing or thin where the documents disagree with the KB (Risk Not Addressed has no binding for that reason). The quality figures later in this document are what show whether the cards work.

### The card counts (state of 2026-12-12)

| Count | What it is | Used by |
|---|---|---|
| 65 rule cards | the cards stored in the Studio's database (`studio.db`) | the cards file the Studio generates for each run |
| 65 rules in the catalog | `Rule_Catalog.json` at that date (69 since 2026-12-16, see the update below) | judge packets and the export |
| 45 rule types in the KB | the KB build `kb-20261211T040518Z` (150 documents, 28,451 rule instances) | pass 1 (Match) |

All 45 KB rule types are in the catalog. The other 20 cards are new rules with no instance in any KB document, and are rated NONE. The observed label on a card says how often the rule is seen in the KB: HIGH 23, MEDIUM 8, LOW 14, NONE 20. All 65 cards have guidance, and 64 have binding; Risk Not Addressed has none, because the Confluence page and the KB disagree about it. A KB document carries a median of 4 rule types (mean 5.1, maximum 17), so a typical parent supplies about 5 of the 65 rules.

**Update, 2026-12-16.** The newer KB `kb-20261216T172213Z` (148 documents, 52 rule types in use) holds four rule types that were not in the catalog. Pass 1 stopped with "Rule ... is not in the catalog" for every document whose parent carried one of them. They were added to `Rule_Catalog.json`, which now has 69 rules, using the parameter structure stored in their KB instances: Flow Data (AND/OR with Visibility Control), Flow Link to Risk (by Column), Flow Link to Risk Multiple (by Column) and Flow Risk (Risk Summary Fields). Their cards were drafted from those instances (591, 66, 22 and 2 instances) and activated in the Studio the same day; the two with the fewest instances (22 and 2, each in one document) rest on thin evidence and are worth a second look by the rule owners. The seed `Rule_Cards.json` now holds all 69 cards. Three pairs of equivalent rules (each new variant with its older one) were added to `rule_families.json` and enabled, so pass 3 does not suggest one where the other is already placed. The two by-Column Flow Link to Risk rules place table columns. The export gives such a column the id of the target's `<col>` element, and the Word converter writes none, so their exported instances count as placeholders, as the other by-Column rules do. Whole-column placements are valid for the judgement since 2026-12-16 (they were rejected before, which left every by-Column item unusable).

### Which rules reach the model

- **Pass 1 and 2** work only on rules that the parent carries as instances. A rule with no parent example is never proposed. Rule types with no instance anywhere in the KB (the 20 new ones) cannot be proposed at all.
- **Pass 3** can offer other rule types as advice. In a normal run it offers only cards rated HIGH or MEDIUM (the default in `SuggestionConfig`) and does not suggest a rule for a table where passes 1 and 2 already placed it, nor one that does the same job as a placed rule (the equivalent pairs in `KB_Config\rule_families.json`; a rule placed on another table can still be suggested). For each offered rule it uses only the card's purpose line and its first guidance line; the binding is not used. Its suggestions are advisory and are not applied. With the option `--offer-gated` on the `suggest` command, the LOW and NONE cards are offered too, but a suggestion for one of them is kept only when its evidence quotes an author comment of the document. In the Studio it is the check box "Also look for rarely used rule types (pass 3)" on the Assign rules page; it is off on every page load and applies to the next run only.
- **Pass 4** works only on tables that have an applied placement, and gets no rule cards; what it needs is the KB source's control kinds and row hierarchy.

| # | Parent example | KB-wide rating | Guidance | Binding | Pass 1 and 2 | Pass 3 (advice) | Rules today | Result |
|---|---|---|---|---|---|---|---|---|
| 1 | yes | HIGH, MEDIUM or LOW | yes | yes | judged | not needed | 44 | strong |
| 2 | yes | HIGH, MEDIUM or LOW | yes | no | judged | not needed | 1 | strong |
| 3 | no | HIGH or MEDIUM | yes | yes | never proposed | can suggest | 30 | advice only |
| 4 | no | HIGH or MEDIUM | yes | no | never proposed | can suggest | 1 | advice only |
| 5 | no | LOW | yes | yes | never proposed | only with the option, and only with a comment quote | 14 | not reached in a normal run |
| 6 | no | NONE (new rules) | yes | yes | never proposed | only with the option, and only with a comment quote | 20 | not reached in a normal run |

The counts are per rule, not per document. A rule in row 1 or 2 for one document is in rows 3 to 5 for another, depending on the parent. Rows where guidance is missing have no rules today, so they are left out. Which cards have no example for a given target depends on that target's parent.

### What it means for a new target package

- The 20 new cards have no effect yet. Pass 1 cannot propose them, and pass 3 excludes NONE in a normal run. They start to work only when a parent gains an example of the rule, or when pass 3 is run with the option that offers them.
- When the parent has no example, 34 of the 65 rules (the 14 LOW and the 20 NONE) do not reach the model in a normal run. That is 52%; with the earlier 45 cards it was 14 of 45 (31%).
- Guidance and binding improve pass 1 only for the rules the parent carries, about 5 per document. For the rest, the model sees at most a one-line purpose and use-when line, in pass 3 and only for HIGH and MEDIUM.
- The measured quality figures (pass 1 and 2 precision 99.8%, recall 95.4%; pass 3 produced 25 and 23 suggestions with 0 hits against the BA key) cover rows 1 and 2 on the earlier 45 cards. They predate the card text and heading changes and have not been re-measured on the 65 cards.

Open options for reaching the rules in rows 5 and 6: (a) let pass 3 also offer LOW and NONE cards. This now exists as the `--offer-gated` option of the `suggest` command (in the Studio, a check box on the Assign rules page), with a guard: such a suggestion is kept only when it quotes an author comment, and the equivalent-rule pairs remove the duplicates. It adds up to 34 index lines per call. A replay of an earlier test with all 65 rules offered (43 suggestions in 5 documents) gave 11 suggestions from the NONE-rated rules: 4 covered by an equivalent rule already placed, 4 without a comment quote, and 3 kept (all quoting explicit comments). That is a promising sign, not proof: the 3 need a BA's verdict (Good, Duplicate or Wrong) and the option should be tried on all 21 documents of a title first; (b) add a separate step for rules the parent lacks; (c) fill the guidance and binding, and examples, from other KB documents.

Rule cards and prompts can be edited with versions in the Studio's Manage Instructions tab; every run uses the active versions. The rule cards live only in the Studio's database, and the rule catalog gives each rule's identity and parameters.

## Rule card examples and templates

A rule card tells the model what a rule type is and when to use it. An **example** is a short, concrete case that you attach to one card: "in a table that looks like this, this rule goes on that cell, and here is why". It is the way to teach the model a convention that the card's general text cannot express, such as how your firm lays out a sign-off row.

### What an example looks like

Examples are written in a form, not as free text. For each rule type the form is built from that rule's own parameters (taken from the rule catalog), so a Question Unanswered card offers `cell`, `Answer`, `Target` and `Reference`, and another rule offers its own. Above the form a collapsed block shows what the rule is for, taken from the card. One example has:

| Field | What you give | Limit |
|---|---|---|
| Result | Assign (the rule belongs here) or Reject (a case where it must not be placed) | one of two |
| Table header | the header row of the table, in the document's own words | one line, 200 characters |
| Row | the text of the row's label cell | one line, 200 characters |
| Parameters | for each parameter of the rule: which cell it points at (label, answer, header, data, section, other), the control type if it matters (for example `date`), and a short note. A parameter you do not use is left as "not used" | note 120 characters |
| What decides it | up to 4 ticks from a fixed list: row text identity, column role, author comment, control type, parallel row order, table header, parameter contract | at most 4 |
| Why | one sentence | 200 characters |

A card can have up to 5 examples. The Studio checks each one against the rule: a parameter that the rule does not have, an Assign example with no parameter, a missing reason, a line that is too long, or a code fence is refused with a message. Below the form it shows the exact text the model will get, for example:

```text
EXAMPLES (from the business; illustrative only, do not copy blindly)
Example 1 (ASSIGN)
  Situation: table header "REPORT DATE: |"; row "REPORT DATE:"
  Placement: Target = answer cell (date control)
  Signals: row text identity; column role
  Why: Same label, paired answer cell.
```

The structure is deliberate. It leaves little room for creative prose, it uses the same words as the packet (table, row, cell, label, answer), and it makes every example comparable. Examples written as free text before the form existed are still accepted and are sent as they are; the form offers to replace them.

### How they reach the model

- You write them in **Manage Instructions**, on the card. Saving makes a new version of the card with its examples; activating it makes that version the active one. Every change is recorded with your name and a reason.
- They are used by every run, and only for the cards you tick under "Examples for this run" on the Assign Rules page. A card that is not ticked is sent without its examples.
- The ticked examples are added after the card's text, so they travel inside the **rule definition** of each packet. That means they reach **pass 1 and pass 2**. They do not reach pass 3, which uses only a card's purpose line and its first guidance line, or pass 4, which gets no rule cards.
- A Dynamic run keeps a snapshot of exactly what it used, including which cards had examples.

### What they can do for you

- **Settle local conventions.** The model reads a general card. An example shows how this kind of table is really annotated.
- **Tell near-identical rules apart.** Sibling rules (a cell-level rule and a table-level one, a plain one and a Clear If one) look alike. An example plus a reason shows which one fits which situation.
- **Teach what to refuse.** A Reject example ("a date in a header row with no row-level association: do not place the rule") cuts down wrong placements as much as an Assign example cuts down misses.
- **Reduce "unsure" answers.** When the model has seen a similar case it is more willing to commit, and its reason is easier for a reviewer to follow.
- **Be consistent.** The same example is shown on every packet that uses the rule, so the same situation is judged the same way.

### What can go wrong

The model reads the examples as part of the instructions, so a bad example can change many answers at once.

| Risk | What it looks like | What to do |
|---|---|---|
| Copying instead of understanding | The model copies the example's wording or position and places the rule where the example did, even when this document differs | Use the document's own words, not coordinates; keep at least one Reject example; read "illustrative only" as a rule for yourself too |
| Leaning towards "assign" | Mostly Assign examples make the model assign more, and with higher confidence, so false placements rise | Balance Assign and Reject examples; check the Differs count and the Decide lane |
| Conflict with the card | An example that disagrees with the card's guidance confuses the model; it may follow either | Read the card first; fix the card, not just the example |
| One title leaking into another | An example taken from one title carries that title's habits to a title that works differently | Write what is true across titles; test on a second title |
| More text on every packet | Each example is repeated in every packet that uses the rule. Packets get larger, more of them are split, and the run costs more | Keep to 2 or 3 examples per card; one line each |
| Going stale | A form changes and the example still describes the old layout | Examples are versioned; review them when the card or the form family changes |
| Hiding a problem | If an example is only tried together with other changes, a regression is invisible | Compare with a run of the same document without the example |

### How to try an example safely

1. Add the example on the card and save it as a new version with a reason. It is not used until you activate it.
2. Run one document without the example and keep that result: create its CMS file in step 3 and copy it aside, and note the numbers of the Review step. A new run replaces the earlier result.
3. Activate the card, tick its examples under "Examples for this run" and run the same document again.
4. Compare the two results in the Review step and with the saved file. Items that **differ** between the runs are where the example mattered. Look at those first.
5. Open the **Debug** box of the Judge stage, then Request, and check that the example is in the rule definition of the packet you expect.
6. If the result is better, keep the example. If not, activate the card's earlier version again (or leave its examples unticked). Nothing else has to be undone.

## What is in this repository
Code, unit tests, the routing configuration, the optional lineage manifest, comparison tools, a small synthetic test fixture, and the four module notes. There is one rule catalog, `KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json`; the processor, the shapes creator and the Studio all read it from there (or from `--catalog`), and `python tools/check_rule_catalog.py` reports any other copy that has drifted from it. The catalog and a seed of the rule cards (`Rule_Cards.json`, an export of the Studio) are tracked because the repository is private. After cloning, start the Studio, import the prompts, then import the seed in Manage Instructions (preview first, with "Also activate the cards of rules that have no card yet" ticked so the cards are usable at once).

Not included, because it is proprietary or too large:
- `KB_InputPackageProcessor/KB_InputPackages/`: the source documents.
- `KB_InputPackageProcessor/KB_OutputResults/`: processor outputs and builds.
- `KB_Master_Shapes_Creator/KB_Work/`: the generated database (about 3 GB) and work builds.
- `KB_Master_Shapes_Creator/baseline/`: counts from the old database, used for comparisons.
- `KB_Rules_Assigner/KB_Rules_Work/`: run databases and run output.
- `KB_Rules_Studio/KB_Work/`: the Studio's job records and logs, the title copies, and the KB builds it makes (`kb/`; several GB each).
- `KB_Rules_Assigner/KB_Config/AzureOpenAI.config`: the Azure OpenAI settings with the API key. Create it locally; it is never committed.

Without these the code builds and the unit tests run, but the full chain cannot. See "If the data is not in the repository" in each module note for the exact folders and files to supply. The root `.gitignore` lists these data folders, so data copied in is not picked up by `git status`.

## First run from a clone
Checked on a fresh clone: all four modules build and pass their tests (no test is skipped), and the Studio starts with no configuration.

1. Build as in "Quick start" (the assigner is installed before the Studio is built).
2. Start the Studio and open Manage Instructions. Press "Import the prompts", then open "Export and import of rule cards", choose `KB_Rules_Assigner\KB_Config\catalogs\Rule_Cards.json`, tick "Also activate the cards of rules that have no card yet", preview, and save. The 69 cards become active after one check.
3. Get from the maintainer what is not in git (nothing below is created by the code):

| Needed for | What | Where it goes |
|---|---|---|
| Assigning rules | A knowledge base: the backup of `kc_reference.db` (about 3 GB), which is the quick way, or the input packages to build it | `KB_Master_Shapes_Creator\KB_Work\kc_reference.db`, or the packages in `KB_InputPackageProcessor\KB_InputPackages\` (any folder works in the Studio's Knowledge Base workspace) |
| The four model passes | Azure OpenAI endpoint and key, either `AzureOpenAI.config` (`endpoint=` and `apiKey=` lines) or the variables `AZURE_OPENAI_ENDPOINT` and `AZURE_OPENAI_API_KEY` | `KB_Rules_Assigner\KB_Config\` |
| A title to assign | A folder with an `Html` subfolder; any place on the machine | Chosen in Target Title Setup |
| Comparing with the old database | `kc_inheritance.db` and `baseline\` | Only for the comparison tools |

The Studio's own databases (`studio.db`, the assigner's `runs.db`) are created on first use.

## Quick start
Requirements: JDK 25 and Maven. Python 3 is needed only for the small comparison tools described under "Tests" below, not to build or run anything else. Developed and run on Windows with PowerShell. On Windows also run `git config core.longpaths true` before cloning, because some input paths are long.

```powershell
# build the jars
cd KB_InputPackageProcessor\JavaCode; mvn package; cd ..\..
cd KB_Master_Shapes_Creator\JavaCode; mvn package; cd ..\..
cd KB_Rules_Assigner; mvn package; cd ..   # optional, see its module note
cd KB_Rules_Assigner; mvn install -DskipTests; cd ..; cd KB_Rules_Studio; mvn package; cd ..   # optional web UI, see its note

# 1. input build from the packages in KB_InputPackages (supply them first)
cd KB_InputPackageProcessor
java -jar JavaCode\target\kb-input-package-processor.jar all

# 2. reference database from that build
cd ..\KB_Master_Shapes_Creator
java -jar JavaCode\target\kb-master-shapes-creator.jar all --build-dir ..\KB_InputPackageProcessor\KB_OutputResults\staging\<buildId>
```

Options, the later stages (`verify`, `validate`, `publish-check`) and the comparison with an old database are described in the module notes.

To use the web app on top of a finished KB:

```powershell
# 3. the Rules Studio (needs the Azure config for the model passes)
java --enable-native-access=ALL-UNNAMED -jar KB_Rules_Studio\target\kb-rules-studio.jar `
  --kb-db <path to kc_reference.db> --assigner-home KB_Rules_Assigner `
  --processor-home KB_InputPackageProcessor --shapes-home KB_Master_Shapes_Creator `
  --work-dir KB_Rules_Studio\KB_Work
# then open http://127.0.0.1:8095/
```

## Glossary
- **Target / new document**: the clean document that needs rules.
- **KB**: the reference database (`kc_reference.db`) built from already-ruled documents.
- **Parent / KB source**: the KB document whose rules the target inherits.
- **Rule instance**: one rule on one KB document: a rule type plus its parameters, each pointing at a cell, row or control.
- **Item**: one line of the result and the review page; the unit that is counted, applied or left out.
- **Proposal**: Match's output for one parent rule instance, with the program's target cells. The model does not see those cells.
- **Placement**: the table, row and cell a parameter ends up on. The model's placement is the applied one. Nothing is written into the document until the CMS file is made.
- **Engine**: the program's own Match result, kept only for the agree / differ signal.
- **Suggestion**: a pass 3 idea for another rule type. Advice only; never an item.
- **Markup entry (control, child row)**: a pass 4 result. A *control* says that an empty cell needs an input (text, number, amount, percentage, date, sign-off, target, drill-down target or drop-down); a *child row* says that a row sits under an earlier row, with a level. Applied entries are written into the exported HTML; the others are listed for review. Never an item.
- **Equivalent rule types (rule family)**: two rule types that do the same job, such as a cell-level rule and its table-level version. Pass 3 does not suggest one where the other is already placed. The pairs are listed in `KB_Config\rule_families.json`.
- **Left out**: a pass 3 suggestion that the program did not keep, shown in the Review step with its reason (covered by an equivalent rule type, already placed, or without a quote from an author comment).
- **Rarely used rule types**: the cards rated LOW or NONE. Not offered to pass 3 in a normal run; with the `--offer-gated` option they are offered, and a suggestion for one is kept only if it quotes an author comment.
- **Debug view**: the collapsed box under each model stage on the Assign Rules page, with the exact request and the raw answer of every model call, including retries.
- **Instructions**: the Studio gives the model the active prompts from Manage Instructions and the rule cards it generates from the rule catalog and the active card versions, plus the examples you tick. The Static mode that used the built-in files was removed.
- **Rule card example**: a short, structured case attached to one rule card (what the table and row look like, which cell each parameter points at, and why). Sent to passes 1 and 2, for the cards you tick.
- **Lane**: the review group of an item (Pass 1 · HIGH, no warning; Pass 1 · MEDIUM/LOW, no warning; Pass 1 · rejected or unsure; Flagged; Pass 2 · accepted; Pass 2 · needs review; Pass 2 · not assigned).
- **Agreement**: whether the model and program chose the same table, row or cell locations (Model agrees with Engine, Differs, Model only (no engine placement), Engine only, Neither placed); pass 2 items are Not compared.
- **Recipe / bundle**: one reusable piece of a rule at a table shape, and all the recipes needed to apply one rule to one table shape. Used by the fallback path.
- **Run**: one assignment of one document, with its own id, its rows in `runs.db` and its files.

## Tests
- `mvn test` in each `JavaCode` folder, and in `KB_Rules_Assigner` and `KB_Rules_Studio` (each a build from its own folder).
- `python -m unittest test_compare_tools` in `KB_Master_Shapes_Creator/tools`. This tests the Python comparison tools, see below.
- `python -m unittest test_check_rule_catalog` in `tools` (repository root). This tests the check that finds a rule catalog differing from the shared one; run `python tools/check_rule_catalog.py` to apply it.

### What Python is for (and who needs it)
The system itself is all Java: the processor, the shapes creator, the assigner and the Studio never call Python. The four scripts in `KB_Master_Shapes_Creator/tools/` are offline helpers for the people who **build and check a KB**:
- `compare_dbs.py` compares two reference databases table by table, to show that a new KB build holds the same content as an older one.
- `compare_exports.py` compares two `MASTER_SHAPES` export folders. Two builds of the same input should come out identical.
- `snapshot_old_db.py` takes counts from the old database; `baseline\old_db_baseline.json` came from it.
- `test_compare_tools.py` holds the unit tests of the two comparers.

**Business analysts and reviewers never need Python.** They work only in the Rules Studio in the browser: add a title, confirm a parent, assign, review, download. The same goes for anyone who uses a KB that someone else built. Python matters only to a developer or KB owner who rebuilds the KB and wants proof that the rebuild did not change anything. The scripts are committed to git; their `__pycache__` folders are not.

`.gitattributes` in the processor and shapes creator modules keeps git from changing line endings in the data files, whose sha256 hashes are recorded in the manifests. Do not remove it.