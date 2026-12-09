---
name: kc-kb-context-editor
description: 'Use when adding, modifying, moving or deleting source code in this repository, or when artifact context (Javadoc, package notes, module notes) may be missing or out of date. Reads system, module and component context before the change, then creates or updates artifact context for the changed files and checks it against the implementation and the task.'
---

# Context editor

Context layers and where they live are listed under "Context map" in `.github/copilot-instructions.md`.

## Before editing

1. Read the task brief and its acceptance criteria. Locate the applicable system context (`README.md`), module note, and component context (the package note or `package-info.java`).
2. Use the system context for the business purpose, scope and constraints. Use the module note for responsibilities, interfaces and dependencies. Use the component context for the owner of the behavior, its contracts and its dependencies.
3. Read the affected source, its existing context, and the relevant tests. Identify where the change belongs. If the task needs a new component boundary or dependency and the placement is unclear, ask the developer.

## After editing

1. Review the changed and newly created source artifacts: Java classes, Python files, SQL and migrations, scripts, and config.
2. Put each artifact's context where its layer says: Javadoc on the class (or `package-info.java` for a package) for Java, a module docstring for Python. Create `<filename>.context.md` beside the file only when the file cannot hold comments. When an artifact moves or is removed, update its context and every reference to it.
3. For each artifact capture only what the code cannot show on its own:
   - **Purpose.** The business rule or technical need it serves.
   - **Place.** Its component, role, and relevant callers or dependencies.
   - **Contract.** Inputs, outputs, side effects, failure behavior, or constraints a maintainer needs.
   - **Verification.** The test, fixture or scenario that demonstrates the behavior.
4. Keep it short. One line when the purpose is obvious. Use up to four lines, one per item above, only for behavior that is not obvious from the code. A package or component note stays under 60 lines. Do not restate the code, and do not paste proprietary data.
5. Use the implementation and tests to establish what the artifact does, and the brief and higher-level context to establish why it exists. Flag unsupported claims and disagreements between the sources. Update the module note or component note when the change affects a responsibility, dependency or contract documented there.
6. Return a short list of changed artifacts and their context locations. Flag any unresolved gaps for the main agent and the reviewer.

## Example (Java class Javadoc)

```java
/**
 * Purpose: reads titles and form-code prefixes for routing from KB_Config/routing.json.
 * Place: used by ReferenceRoutingBuilder; shared KBCR titles must be a subset of titles.
 * Contract: throws IllegalArgumentException for a bad prefix, a duplicate title or a shared title that is not a title.
 * Verification: RoutingConfigTest.
 */
```
