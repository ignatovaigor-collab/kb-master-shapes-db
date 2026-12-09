# Project Guidelines

Two Java modules that build a reference database of table shapes, anchors, recipes and bundles. The pipeline, options and run steps are in [README.md](../README.md) and in the module notes listed under "Context map".

## Build and test
- Java 25 and Maven. JDK 25 must be on `PATH` or `JAVA_HOME`. If `mvn` reports that `JAVA_HOME` is missing, ask the developer which JDK 25 to use and set it for that terminal session only. Each module builds from its own `JavaCode` folder: `mvn -B package` builds the jar and runs the tests.
  - `KB_InputPackageProcessor/JavaCode`
  - `KB_Master_Shapes_Creator/JavaCode` (its chain smoke test is skipped when the processor jar or the catalog is missing)
- Python 3 comparison tools: `python -m unittest test_compare_tools` in `KB_Master_Shapes_Creator/tools`.
- Windows with PowerShell 5.1. Write commands for PowerShell. `mvn` may not be on `PATH`; use its full path. Maven writes JVM warnings to stderr, so `2>&1` shows a `NativeCommandError`; judge the build by `$LASTEXITCODE` and `BUILD SUCCESS`.

## Data and safety
- These folders hold proprietary data and are not in git: `KB_InputPackages`, `KB_OutputResults`, `KB_Config/catalogs`, `KB_Work*`, `baseline`. Do not copy their content into code, notes, commits or answers.
- Never create, commit or print a file with credentials. A new config that holds secrets needs an ignore entry first.
- Do not modify or delete existing data folders. Builds are immutable. Use a new `--work` folder for a new run.
- Never run `git push`, `git add .` or force operations. Commit only when asked, and add files by name.
- Never point the stage tools at the old `kc_inheritance.db`, and never use `--publish`.
- Never edit an existing schema migration in `InheritanceMigrations.java`. Add a new one at the end.

## Context map
Context is documentation that explains what the code is for. Read it before changing code and before answering questions about how the code works.

| Layer | Where it lives |
| --- | --- |
| System | `README.md` |
| Module | `KB_InputPackageProcessor/KB_InputPackageProcessor.md`, `KB_Master_Shapes_Creator/KB_Master_Shapes_Creator.md` |
| Component (a Java package) | Processor: `JavaCode/src/main/java/com/knowledgecoach/kb/inputprocessor/<package>/<package>.md`. Shapes creator: `package-info.java` in `com/knowledgecoach/kb/shapes` and `.../shapes/manifest`. |
| Artifact (a file) | Class-level Javadoc for Java, a module docstring for Python. A `<filename>.context.md` beside the file only when the file cannot hold comments (for example JSON). |

## Source change workflow
When acting as the main implementation agent on a task that adds, modifies, moves, or deletes source code, read and follow `.github/skills/kc-kb-context-editor/SKILL.md` before the first source edit. Creating and updating context notes under this workflow is requested work.

After the source changes, inspect the actual changes for this task, including newly created files. Apply the skill to every affected artifact. Create missing context, update inaccurate context, and preserve existing context that still describes the artifact accurately.

Run the relevant existing tests (see "Build and test"). If a failure was introduced by this change, diagnose it, correct it, and rerun the affected tests. Report any verification you could not complete.

After updating the code and context and running the tests, delegate an independent review to the `kc-kb-context-reviewer` agent. The reviewer is read-only and has no git, so supply the task brief or acceptance criteria, the changed-file list, the diff, the test command with its totals, and the findings of any earlier round. Ask the reviewer to inspect the candidate in the current worktree.

Address supported findings. If you change the candidate after review, repeat the affected context checks and tests, then send the revised candidate for review. Do at most two review rounds per brief; a changed brief starts a new count. If the verdict is still not PASS, stop and report the open findings.

Before reporting the change ready, identify the changed artifacts, where their context lives, the test results, and the reviewer's verdict. If review is unavailable or a required check remains unresolved, report the blocker. Do not commit or push unless asked.
