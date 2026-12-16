// Assign Rules step 1: assign rules to the confirmed document (match, LLM passes 1 to 4, consolidate) as one background job.
import { batchBody } from "./batchview.js";
import { clear, h, number } from "./dom.js";
import { assignProgress, liveAssign } from "./assignprogress.js";
import { hasResult, runOf } from "./mode.js";
import { STAGE_TIP } from "./tips.js";

export function renderAssign(app, el) {
  const { target, title, config, kb, targets } = app.state;
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "STEP 1 OF 3" }), h("h2", { text: target ? `Assign rules to ${target.code}` : "Assign rules" })),
    target ? h("span", { class: "metric-chip", text: target.stage.replaceAll("_", " ").toLowerCase(), title: STAGE_TIP[target.stage] }) : null);
  if (!target) {
    clear(el, heading, h("div", { class: "empty-state" }, "Choose a document first. ",
      h("button", { type: "button", class: "button primary", onclick: () => app.goSetup(title ? 2 : 1) }, title ? "Open Target Title Setup" : "Add a title package")));
    return;
  }
  if (target.busy && target.stage === "ASSIGNING") {
    clear(el, heading, app.state.batch?.view === "assign" ? packageBox(app) : null, liveAssign(app, "Assigning rules"));
    return;
  }
  const azure = Boolean(config?.azure?.configured);
  const build = kb?.builds?.find(b => b.usable);
  const confirmed = target.parentMode === "CONFIRMED";
  const { instr } = app.state;
  const done = hasResult(target);
  const checks = h("ul", { class: "checklist" },
    check(confirmed, `KB source confirmed: ${target.parentForm ?? "none yet"}`),
    check(Boolean(build), build ? `KB build ${build.buildId} (${build.status}${build.shadowOnly ? ", shadow runs only" : ""})` : "No usable KB build"),
    check(azure, azure ? "Azure OpenAI is configured" : "Azure OpenAI is not configured (endpoint and apiKey in the assigner's AzureOpenAI.config)"),
    check(Boolean(instr?.imported), instr?.imported ? "Prompts and rule cards are ready (Manage Instructions)" : "The prompts are not imported or no rule card is active yet (Manage Instructions)"),
    instr?.imported && instr.missingCards ? h("li", { class: "check-bad", title: "A rule without an active card is not offered in pass 3, but passes 1 and 2 still know it. Create its card in Manage Instructions." },
      h("span", { class: "check-mark", text: "!", "aria-hidden": "true" }), `${number(instr.missingCards)} catalog rules have no active rule card (Manage Instructions)`) : null);
  const blocked = !confirmed ? "Confirm a KB source for this document in Target Title Setup first" : !build ? "There is no usable KB build" : !azure ? "Azure OpenAI is not configured"
    : !instr?.imported ? "Import the prompts and activate the rule cards in Manage Instructions first" : target.busy ? "Another action is running for this document" : "";
  const assign = h("button", { type: "button", class: "button primary", disabled: Boolean(blocked),
    title: blocked || "Start the job with the active prompts and rule cards of Manage Instructions: Match, four model passes, then Consolidate. Nothing is written to the document." },
  done ? "Assign again (replaces the result)" : "Assign rules");
  assign.addEventListener("click", async () => {
    if (done && !window.confirm(`Assign ${target.code} again?\n\nThe earlier result is deleted when the new run starts: its rows in the run database and the result and CMS files in the work folder. `
      + `If the new run fails, ${target.code} has no result. Download the CMS file first if you need it.`)) return;
    assign.disabled = true;
    try {
      await app.api.assign(title.titleId, target.code, "dynamic", chosenExamples(app), app.state.offerGated, app.state.markupMedium);
      await app.refresh();
    } catch (error) {
      app.notify(error.message);
      assign.disabled = false;
    }
  });
  const failure = target.dynamic?.state === "FAILED" ? `The last assignment failed: ${target.dynamic.message ?? "see the job log"}` : null;
  clear(el, heading,
    confirmed ? null : h("div", { class: "notice info-notice" }, h("strong", {}, `${target.code} has no confirmed KB source yet. `),
      `${number(targets.filter(t => t.parentMode !== "CONFIRMED").length)} of ${number(targets.length)} documents need one. `,
      h("button", { type: "button", class: "button primary", title: "Go to Target Title Setup, step 2, to rank and confirm the KB source", onclick: () => app.goSetup(2) }, "Choose the KB source")),
    h("p", { class: "explanation", text: "For each rule of the KB source, the Studio finds the matching table, row and cell in the document (Match). The model then decides each one (pass 1), checks other rows for the same rules (pass 2), suggests other rule types for you to consider (pass 3) and says which empty cells need an input control and which rows are child rows (pass 4). The program combines the results. Nothing is written to the document, and the model never writes to it; you review the result in the next step." }),
    modeBox(app),
    gatedBox(app),
    markupBox(app),
    checks,
    failure ? h("div", { class: "notice error-notice", text: failure }) : null,
    done ? h("div", { class: "notice success-notice" }, h("strong", {}, "Assigned. "),
      `${target.dynamic.message ?? ""} Run ${runOf(target)}.`,
      snapshotNote(app, target.dynamic.snapshotId)) : null,
    assignProgress(app, done ? "summary" : "preview"),
    h("div", { class: "panel-actions split-actions" },
      h("span", { class: "subtle", text: done ? "A new run replaces this document's earlier result." : "Usually two to five minutes; a large document takes longer." }),
      h("div", { class: "action-cluster" },
        done ? h("button", { type: "button", class: "button secondary", title: "Open the Review step to look at every placed rule", onclick: () => app.go(2) }, "Review the result") : null,
        assign)),
    assignAllBox(app, azure && Boolean(build)),
    cleanupBox(app));
}

/** What the next run uses, and the choice of examples. */
function modeBox(app) {
  return h("div", { class: "mode-box" },
    h("p", { class: "subtle", text: "The model gets the active prompts and rule cards of Manage Instructions, and the examples you tick." }),
    examplesPicker(app));
}

/** Pass 3 option: also offer the rarely used rule types (rated LOW or NONE); applies to the next run only. */
function gatedBox(app) {
  const input = h("input", { type: "checkbox", checked: app.state.offerGated });
  input.addEventListener("change", () => { app.state.offerGated = input.checked; });
  const tip = "Offer pass 3 the rule types rated LOW or NONE as well as HIGH and MEDIUM. A suggestion for one of them is kept only when it "
    + "quotes a comment written by the author of this document. Advice only: never applied or exported. Next run only.";
  return h("div", { class: "mode-box" },
    h("label", { class: "example-choice", title: tip }, input, h("strong", { text: " Also look for rarely used rule types (pass 3)" })),
    h("p", { class: "subtle", text: "Pass 3 gives advice only. Normally it looks at the rule types rated HIGH or MEDIUM. Tick this to offer it the LOW and NONE ones too, "
      + "which passes 1 and 2 only reach when the parent document has an example. A suggestion for such a rule is kept only if it quotes a comment written by the author "
      + "of this document. Nothing from pass 3 is applied or exported. It adds some tokens to pass 3, applies to the next run only, and does not change passes 1 and 2." }));
}

/** Pass 4 option: apply controls the model is medium confident about too (on by default); child rows always need high confidence. Next run only. */
function markupBox(app) {
  const input = h("input", { type: "checkbox", checked: app.state.markupMedium });
  input.addEventListener("change", () => { app.state.markupMedium = input.checked; });
  const tip = "Pass 4 proposes input controls and child rows. Controls with HIGH or MEDIUM confidence are applied. Untick this to apply only HIGH ones. "
    + "Child rows are always applied at HIGH only, because a wrong parent changes how rules cascade. Everything not applied is listed in the Review step. Next run only.";
  return h("div", { class: "mode-box" },
    h("label", { class: "example-choice", title: tip }, input, h("strong", { text: " Apply medium-confidence controls (pass 4)" })),
    h("p", { class: "subtle", text: "Pass 4 decides which empty cells get an input control and which rows are child rows of another row. Controls the model is highly or medium confident about go into the .html file; "
      + "untick this to apply only the highly confident ones. Child rows stay at high confidence only. Entries that are not applied are listed in the Review step. It applies to the next run only." }));
}

/** The rule ids whose examples go to the model in this run: only ticked cards that really have examples. */
function chosenExamples(app) {
  const { instr, examples } = app.state;
  return (instr?.cards ?? []).map(c => c.key).filter(key => examples.has(key));
}

function examplesPicker(app) {
  const { instr, examples } = app.state;
  if (!instr?.imported) return h("p", { class: "subtle", text: "Import the prompts and activate the rule cards in Manage Instructions to use them here." });
  if (!instr.cards.length) return h("p", { class: "subtle", text: "No rule card has examples yet. Add examples to a card in Manage Instructions and they can be chosen here." });
  const set = on => { for (const c of instr.cards) (on ? examples.add(c.key) : examples.delete(c.key)); app.go(1); };
  const boxes = instr.cards.map(c => {
    const input = h("input", { type: "checkbox", checked: examples.has(c.key) });
    input.addEventListener("change", () => { if (input.checked) examples.add(c.key); else examples.delete(c.key); });
    return h("label", { class: "example-choice", title: `Send the examples of this card to the model in the next run: ${c.name}` }, input, ` ${c.name}`);
  });
  return h("div", { class: "examples-picker" },
    h("strong", { text: "Examples for this run" }),
    h("p", { class: "subtle", text: "Tick the rule cards whose examples the model should see. A card that is not ticked is sent without its examples. The choice is for the next run only." }),
    h("div", { class: "example-list" }, boxes),
    h("div", { class: "action-cluster" },
      h("button", { type: "button", class: "button quiet", title: "Tick every card that has examples", onclick: () => set(true) }, "Tick all"),
      h("button", { type: "button", class: "button quiet", title: "Send no examples", onclick: () => set(false) }, "Tick none")));
}

const snapshots = new Map();

/** Which instruction versions a run used; read once, then shown from memory. */
function snapshotNote(app, id) {
  if (id === null || id === undefined) return null;
  const note = h("small", { class: "block subtle" });
  if (!snapshots.has(id)) snapshots.set(id, app.api.instructionSnapshot(id).catch(() => null));
  snapshots.get(id).then(m => {
    if (!m) return;
    const versions = ["PLACEMENT", "EXTENSION", "SUGGESTION", "MARKUP"].map(k => "v" + (m.prompts?.[k]?.versionNo ?? "?")).join(" / ");
    const edited = Object.values(m.cards ?? {}).filter(c => c.versionNo > 1).length;
    const withExamples = (m.examplesIncluded ?? []).join(", ") || "none";
    note.textContent = `Instructions snapshot ${id}: prompts ${versions} (judge / extend / suggest / markup); ${edited} rule cards edited; examples for: ${withExamples}.`;
  });
  return note;
}

/** The progress of the whole package run; Assign Rules is its one home. */
function packageBox(app) {
  return h("div", { class: "batch-box live", "data-kind": "full" }, batchBody(app, "full"));
}

/** Assigns every document with a confirmed source, one after another, as one job; assigned ones are replaced after a confirmation. */
function assignAllBox(app, ready) {
  const { title, targets, batch, instr } = app.state;
  if (batch) return packageBox(app);
  const confirmed = t => t.stage === "PARENT_CONFIRMED" || (t.stage === "FAILED" && t.parentMode === "CONFIRMED");
  const redo = targets.filter(t => t.parentMode === "CONFIRMED" && hasResult(t)).length;
  const waiting = targets.filter(t => confirmed(t) || (t.stage === "ASSIGNED" && t.parentMode === "CONFIRMED")).length;
  const blocked = !ready ? "Azure OpenAI or a usable KB build is missing" : waiting === 0 ? "No document with a confirmed KB source"
    : !instr?.imported ? "Import the prompts and activate the rule cards in Manage Instructions first" : "";
  const start = async () => {
    const ok = window.confirm(`Assign rules to ${number(waiting)} ${waiting === 1 ? "document" : "documents"}, one after another?\n\n`
      + (redo > 0 ? `${number(redo)} of them ${redo === 1 ? "is already assigned" : "are already assigned"}: each earlier result is deleted (run database rows, result and CMS files) when that document's turn comes. `
        + "If its new run fails, it has no result.\n\n" : "")
      + "Each document goes through four model passes (1 to 4), each in one or more calls, and usually takes one to three minutes; a large one takes longer. "
      + (app.state.offerGated ? "Pass 3 is also offered the rarely used rule types (LOW and NONE), so it reads more rule types per call. " : "")
      + "The model usage is billed. A failing document does not stop the others. You can cancel the job at any time.");
    if (!ok) return;
    try {
      const job = await app.api.assignAll(title.titleId, redo > 0, "dynamic", chosenExamples(app), app.state.offerGated, app.state.markupMedium);
      app.startBatch(job.jobId, "Assigning rules to the whole package", "Assigning the package", "assign");
    } catch (error) {
      app.notify(error.message);
    }
  };
  return h("div", { class: "batch-box" },
    h("strong", { text: "Assign rules to the whole package" }),
    h("p", { class: "subtle", text: "Runs the steps above for every document whose KB source is confirmed, including the ones already assigned: each new run replaces that document's earlier result. The documents run one after another, not at the same time." }),
    h("button", { type: "button", class: "button secondary", disabled: Boolean(blocked),
      title: blocked || `Assign rules to ${number(waiting)} confirmed ${waiting === 1 ? "document" : "documents"}, one after another. You are asked to confirm first.`, onclick: start },
    "Assign rules to all confirmed documents"));
}

/** Removes every assignment result of every title; the confirmed KB sources stay. Needs the word CLEAN. */
function cleanupBox(app) {
  if (app.state.batch) return null;
  const start = async () => {
    const word = window.prompt("Clean up ALL assignment results of every title?\n\nThis deletes every run the Studio made from the run database, and the packets, "
      + "result and CMS files of every document in the work folder. The confirmed KB sources, the KB and the title packages stay; documents go back to "
      + "'parent confirmed'. CMS files you downloaded elsewhere are not touched.\n\nType CLEAN to go on.");
    if (word === null) return;
    try {
      app.startBatch((await app.api.cleanup(word.trim())).jobId, "Cleaning up all assignment results", "The clean-up");
    } catch (error) {
      app.notify(error.message);
    }
  };
  return h("div", { class: "batch-box cleanup-box" },
    h("strong", { text: "Clean up all assignment results" }),
    h("p", { class: "subtle", text: "Deletes every earlier run and its files for all titles, so no old data stays mixed in. Confirmed KB sources are kept." }),
    h("button", { type: "button", class: "button quiet danger", title: "Delete every assignment run and its files. You are asked to type CLEAN first.", onclick: start }, "Clean up all assignment results"));
}

const check = (ok, text) => h("li", { class: ok ? "check-ok" : "check-bad" }, h("span", { class: "check-mark", text: ok ? "✓" : "✗", "aria-hidden": "true" }), text);
