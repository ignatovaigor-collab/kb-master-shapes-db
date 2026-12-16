// The KB source of one document (rank the candidates, then an analyst confirms one or declares none), and the rank-all box.
import { $, badge, clear, h, number, percent } from "./dom.js";
import { how, sourceDetails } from "./explain.js";
import { jobView } from "./jobview.js";
import { batchBody } from "./batchview.js";
import { renderAssign } from "./assign.js";
import { trustBody, trustControl, trustedBy } from "./trust.js";
import { MODE_TIP, STAGE_TIP } from "./tips.js";

const STAGE_TONE = { NEW: "neutral", PARENT_RANKED: "blue", PARENT_CONFIRMED: "green", NO_VALID_PARENT: "amber", ASSIGNING: "blue", ASSIGNED: "green", FAILED: "red" };
export const humanize = value => String(value ?? "").toLowerCase().replaceAll("_", " ").replace(/^./, c => c.toUpperCase());
export const stageBadge = stage => badge(humanize(stage), STAGE_TONE[stage] ?? "neutral", STAGE_TIP[stage]);

/** Every status a document has been through, in order, ending with the current one. */
export function statusTrail(t) {
  const ranked = "Parent ranked";
  const confirmed = "Parent confirmed";
  switch (t.stage) {
    case "PARENT_RANKED": return [ranked];
    case "PARENT_CONFIRMED": return [ranked, confirmed];
    case "NO_VALID_PARENT": return [ranked, "No valid parent"];
    case "ASSIGNING": return [ranked, confirmed, /^waiting/i.test(t.message ?? "") ? "Waiting for its turn" : "Assigning rules…"];
    case "ASSIGNED": return [ranked, confirmed, "Rules assigned"];
    case "FAILED": return t.parentMode === "CONFIRMED" ? [ranked, confirmed, "Failed"] : ["Failed"];
    default: return ["New"];
  }
}

// The candidate the analyst has picked and what they typed; kept across re-renders of the same decision.
let picked = { key: null, documentId: null };
let draft = { analyst: "", rationale: "" };

/** Ranks every document of the package in one job; the trust box decides whether the top source is also confirmed. */
export function batchBox(app, title, targets) {
  if (targets.length === 0) return null;
  if (app.state.batch) return h("div", { class: "batch-box live", "data-kind": "pointer" }, batchBody(app, "pointer"));
  const start = async again => {
    try {
      app.startBatch((await app.api.rankAll(title.titleId, { ...trustBody(), ...(again ? { again: true } : {}) })).jobId);
    } catch (error) {
      app.notify(error.message);
    }
  };
  const redo = targets.filter(t => ["NEW", "PARENT_RANKED", "PARENT_CONFIRMED", "NO_VALID_PARENT", "FAILED"].includes(t.stage)).length;
  const reset = targets.filter(t => t.stage === "PARENT_CONFIRMED" || t.stage === "NO_VALID_PARENT").length;
  const startAgain = () => {
    const ok = window.confirm(`Rank ${number(redo)} ${redo === 1 ? "document" : "documents"} again${trustedBy() ? " and confirm the top source of each as " + trustedBy() : ""}?\n\n`
      + `${number(reset)} confirmed or "no valid source" ${reset === 1 ? "decision is" : "decisions are"} replaced by the new ranking. Documents whose rules are already assigned are left as they are.`);
    if (ok) start(true);
  };
  const waiting = targets.filter(t => (trustedBy() ? ["NEW", "PARENT_RANKED", "FAILED"] : ["NEW", "FAILED"]).includes(t.stage)).length;
  const tip = waiting === 0
    ? (trustedBy() ? "All documents are already ranked and confirmed, or assigned." : "All documents are already ranked.")
    : `This might take a little time, so please be patient: the KB loads once (about 15 seconds), then each document takes about a second (${number(waiting)} waiting). You can leave the page; the job keeps running.`;
  return h("div", { class: "batch-box" },
    h("strong", { text: "Rank the whole package" }),
    h("p", { class: "subtle", text: "Ranks every document that is new or whose earlier ranking failed. The KB loads once (about 15 seconds), then each document takes about a second. With the box below checked it also confirms documents that were only ranked." }),
    trustControl(() => refreshTrust(app)),
    h("button", { type: "button", class: "button secondary", disabled: waiting === 0, title: tip, onclick: () => start(false) }, trustedBy() ? "Rank and confirm all documents" : "Rank all documents"),
    h("button", { type: "button", class: "button quiet", disabled: redo === 0,
      title: redo === 0 ? "No document can be ranked again" : `Ranks ${number(redo)} documents again, also those already confirmed; their earlier confirmation is replaced. Documents with assigned rules are left as they are.`,
      onclick: startAgain }, trustedBy() ? "Re-rank and confirm all" : "Re-rank all documents"));
}

/** Redraws only the batch progress, so the document list stays usable while the job polls. */
export function updateBatchView(app) {
  const boxes = [...document.querySelectorAll(".batch-box.live")];
  if (boxes.length) boxes.forEach(box => clear(box, batchBody(app, box.dataset.kind)));
  else {
    app.renderSetup();
    renderAssign(app, $("#panel-assign"));
  }
}

/** The trust box shows in two panels; both are drawn again when it changes. */
function refreshTrust(app) {
  app.renderSetup();
}

/** options.next, when given, adds a button that confirms the source and then opens the next document that needs one. */
export function renderSource(app, el, options = {}) {
  const { target, decision, title } = app.state;
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("h3", { text: target ? `KB source of ${target.code}` : "KB source" })),
    h("span", { class: "metric-chip", text: decision ? humanize(decision.mode) : "Not ranked", title: decision ? MODE_TIP[decision.mode] : "The KB documents have not been ranked for this document yet." }));
  if (!target) {
    clear(el, heading, h("div", { class: "empty-state", text: "Choose a target document first." }));
    return;
  }
  if (target.busy) {
    clear(el, heading, jobView(app, target.stage === "ASSIGNING" ? "Assigning rules" : "Working on the KB source"),
      h("p", { class: "subtle", text: "Loading the KB and ranking its documents takes about 15 seconds." }));
    return;
  }
  const rank = () => run(app, () => app.api.rankParents(title.titleId, target.code, trustBody()));
  if (!decision) {
    clear(el, heading,
      h("p", { class: "explanation", text: "Rank the KB documents by how well their tables match the target. Similarity finds candidates; it does not prove lineage, so an analyst confirms the source." }),
      how("source", "How the KB source is chosen", sourceDetails(null)),
      trustControl(() => refreshTrust(app)),
      h("button", { type: "button", class: "button primary", title: trustedBy() ? "Rank the KB documents and confirm the top one under your name (about 15 seconds)" : "Compare this document's tables with every KB document and list the best matches (about 15 seconds)", onclick: rank }, trustedBy() ? "Rank and confirm" : "Rank KB sources"));
    return;
  }
  const key = target.code + "|" + decision.decidedAt;
  if (picked.key !== key) {
    picked = { key, documentId: decision.mode === "CONFIRMED" ? decision.parentDocumentId : decision.candidates?.[0]?.documentId ?? null };
    draft = { analyst: localStorage.getItem("studio.analyst") ?? "", rationale: "" };
  }
  const candidates = decision.candidates ?? [];
  const analyst = h("input", { id: "analyst", type: "text", maxlength: 100, value: draft.analyst, placeholder: "Your name", "aria-label": "Analyst" });
  const rationale = h("textarea", { id: "rationale", rows: 2, maxlength: 1000, placeholder: "Why is this the right source? (required)", "aria-label": "Rationale" });
  rationale.value = draft.rationale;
  const confirmButton = h("button", { type: "button", class: "button " + (options.next ? "secondary" : "primary") }, "Confirm this source");
  const confirmNextButton = options.next ? h("button", { type: "button", class: "button primary" }, "Confirm and go to the next document") : null;
  const noneButton = h("button", { type: "button", class: "button quiet" }, "There is no valid source");
  const update = () => {
    const ready = analyst.value.trim() && rationale.value.trim();
    confirmButton.disabled = !(ready && picked.documentId !== null);
    noneButton.disabled = !ready;
    confirmButton.title = confirmButton.disabled ? "Select a candidate and fill in your name and the reason first" : "Record the selected KB document as the source of this document's rules";
    noneButton.title = noneButton.disabled ? "Fill in your name and the reason first" : "Record that no KB document is a valid source; rules cannot be assigned to this document";
    if (confirmNextButton) {
      confirmNextButton.disabled = confirmButton.disabled;
      confirmNextButton.title = confirmButton.disabled ? "Select a candidate and fill in your name and the reason first" : "Record the selected KB document as the source, then open the next document that still needs one";
    }
  };
  const decide = (body, advance = false) => {
    localStorage.setItem("studio.analyst", analyst.value.trim());
    run(app, async () => {
      await app.api.decideParent(title.titleId, target.code, { ...body, analyst: analyst.value.trim(), rationale: rationale.value.trim() });
      if (advance) await options.next();
    });
  };
  confirmButton.addEventListener("click", () => decide({ confirm: picked.documentId }));
  confirmNextButton?.addEventListener("click", () => decide({ confirm: picked.documentId }, true));
  noneButton.addEventListener("click", () => decide({ noValidParent: true }));
  analyst.addEventListener("input", () => { draft.analyst = analyst.value; update(); });
  rationale.addEventListener("input", () => { draft.rationale = rationale.value; update(); });
  update();

  clear(el, heading, decisionNotice(decision),
    how("source", "How the KB source is chosen", sourceDetails(decision)),
    h("div", { class: "candidate-list" }, candidates.map((c, index) => candidateCard(c, index === 0, c.documentId === picked.documentId, () => {
      picked.documentId = c.documentId;
      renderSource(app, el, options);
    }))),
    h("div", { class: "decision-form" },
      h("div", { class: "decision-fields" }, analyst, rationale),
      trustControl(() => refreshTrust(app)),
      h("div", { class: "action-cluster" },
        h("button", { type: "button", class: "button quiet", title: "Rank the KB documents again; this clears the current confirmation", onclick: rank }, trustedBy() ? "Rank and confirm again" : "Rank again"),
        noneButton, confirmButton, confirmNextButton)));
}

function decisionNotice(decision) {
  if (decision.mode === "CONFIRMED") {
    return h("div", { class: "notice success-notice" }, h("strong", {}, `Confirmed: ${decision.parentFormCode} (${decision.parentTitle})`),
      ` by ${decision.analyst ?? "an analyst"}. ${decision.rationale ?? ""}`);
  }
  if (decision.mode === "NO_VALID_PARENT") {
    return h("div", { class: "notice error-notice" }, h("strong", {}, "No valid source."), ` ${decision.analyst ?? ""}: ${decision.rationale ?? ""} Rules cannot be assigned to this document.`);
  }
  return h("div", { class: "notice info-notice" }, "The highest-ranked source is recommended. Choose one and confirm it before assigning rules.");
}

function candidateCard(c, recommended, selected, onPick) {
  return h("div", { class: "candidate" + (selected ? " selected" : "") + (recommended ? " recommended-candidate" : ""), role: "radio", "aria-checked": selected ? "true" : "false", tabindex: 0,
    title: "Click to choose this KB document as the source",
    onclick: onPick, onkeydown: event => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); onPick(); } } },
    h("div", { class: "candidate-identity" }, h("span", { class: "rank", text: "#" + c.rank, title: "Position in the ranking, 1 is the best match" }),
      h("strong", { text: `${c.formCode} · ${c.title}` }), h("small", { text: humanize(c.relationship), title: RELATIONSHIP_TIP[c.relationship] ?? "How this KB document relates to the target" }),
      c.rationale ? h("small", { text: c.rationale }) : null),
    stat("Score", percent(c.score), "score-stat", "Overall match between the target's tables and this KB document, from 0% to 100%"),
    stat("Structure", percent(c.structuralScore), "", "How closely the table layouts match"),
    stat("Tables", number(c.tables), "", "How many tables this KB document has"),
    stat("Rules", `${number(c.ruleInstances)} (${number(c.ruleTypes)} types)`, "", "Rule instances in this KB document, and how many different rule types they cover"),
    h("div", {}, recommended ? badge("Recommended", "blue", "The top-ranked candidate. It is a suggestion, not a confirmation.") : null,
      selected ? badge("Selected", "green", "The candidate that Confirm this source will record") : null));
}

const RELATIONSHIP_TIP = {
  SAME_FORM_CODE: "The KB document has the same form code as the target.",
  STRUCTURAL_SIMILARITY: "Corpus-wide structural candidate. Similarity is evidence, not proof of lineage.",
  ANALYST_MAPPING_REQUIRED: "A configured business-equivalent form. Verify the lineage before confirming."
};

const stat = (label, value, extra = "", tip) => h("div", { class: ("candidate-stat " + extra).trim(), title: tip }, h("b", { text: value }), h("span", { text: label }));

async function run(app, action) {
  try {
    await action();
    await app.refresh();
  } catch (error) {
    app.notify(error.message);
  }
}
