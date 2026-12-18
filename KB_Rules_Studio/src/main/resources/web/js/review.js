// Assign Rules step 2: the consolidated result of the run: every item with its lane, whether it is applied, and why not.
import { badge, clear, h, number, place } from "./dom.js";
import { how, LEFT_OUT_REASON, reviewDetails } from "./explain.js";
import { fileLocation } from "./files.js";

export const LANES = {
  ACCEPT_CANDIDATE: { label: "Pass 1 · HIGH, no warning", tone: "green", rank: 5, help: "Pass 1: the model assigned it with HIGH confidence and no warning (SOURCE_OUTSIDE_DOCUMENT is ignored). Applied, unless it has no KB rule, is skipped by the rule mapping or repeats an applied placement." },
  ACCEPT_EXTENSION: { label: "Pass 2 · accepted", tone: "green", rank: 5, help: "Pass 2: the model assigned it with HIGH confidence and no warning. Applied." },
  QUICK_CHECK: { label: "Pass 1 · MEDIUM/LOW, no warning", tone: "blue", rank: 3, help: "Pass 1: the model assigned it with MEDIUM or LOW confidence and no warning. Applied (same exceptions); look at it quickly." },
  REVIEW_EXTENSION: { label: "Pass 2 · needs review", tone: "amber", rank: 2, help: "Pass 2: the model assigned it, but below HIGH confidence, with a warning, or without a pass 1 placement to supply the KB rule. Not applied." },
  DECIDE: { label: "Pass 1 · rejected or unsure", tone: "amber", rank: 1, help: "Pass 1: the model rejected it or was unsure (UNCERTAIN). Not applied." },
  FLAGGED: { label: "Flagged", tone: "red", rank: 0, help: "Needs a look. Three cases:\n1. The model's answer cannot be used, for example it names a cell that does not exist. Not applied.\n2. The answer has a warning, for example no location for one parameter. Applied unless something else stops it.\n3. The rule type is marked FLAG in rule_mapping.json. Applied unless something else stops it.\nThe Applied column and the line under this label show which case it is." },
  EXTENSION_NOT_APPLIED: { label: "Pass 2 · not assigned", tone: "neutral", rank: 4, help: "Pass 2: the model did not assign it to this row. Not applied." }
};

const REASONS = {
  REJECT: "The model rejected it", UNCERTAIN: "The model was unsure", UNUSABLE: "The placement is not usable",
  NO_SOURCE_RULE: "No KB rule instance behind it", DUPLICATE_PLACEMENT: "Repeats an applied placement", MAPPING_SKIP: "Skipped by the rule mapping",
  BELOW_POLICY: "Below the confidence policy", NO_EXAMPLE_SOURCE: "No usable example to copy from"
};

/** A parameter key g<group>.p<parameter>.r<repeat> as the rule's own parameter name; the engine's cells carry the names. */
function paramName(item, key) {
  const m = /^g(\d+)\.p(\d+)\.r(\d+)$/.exec(key);
  const base = item.engine?.find(e => e.key === key)?.role ?? (m ? `parameter p${m[2]} of group g${m[1]}` : key);
  return m && Number(m[3]) > 0 ? `${base}, repeat r${m[3]}` : base;
}

/** A validator flag (a code, sometimes followed by parameter keys) in plain words: a short label for the row and a full sentence. */
function describeFlag(item, flag) {
  const text = String(flag);
  const space = text.indexOf(" ");
  const code = space < 0 ? text : text.slice(0, space);
  const keys = space < 0 ? [] : text.slice(space + 1).split(",").map(k => k.trim());
  const names = keys.map(k => paramName(item, k)).join(", ");
  const named = names ? ` (${names})` : "";
  const withLocations = /^([A-Z]+)_WITH_PLACEMENT$/.exec(code);
  if (withLocations) {
    const verdict = withLocations[1].toLowerCase();
    return { warning: true, short: `${verdict} but gave locations`, full: `The model answered "${verdict}" but still gave locations, so the answer cannot be used.` };
  }
  switch (code) {
    case "PARTIAL_PLACEMENT": return { warning: true, short: `partial placement${named}`, full: `The model gave no location for: ${names || "a parameter"}. The other parameters were placed.` };
    case "UNKNOWN_KEY": return { warning: true, short: `unknown parameter (${keys.join(", ")})`, full: `The model named a parameter this rule does not have: ${keys.join(", ")}. The answer cannot be used.` };
    case "INVALID_CELL": return { warning: true, short: `cell does not exist${named}`, full: `The model put ${names || "a parameter"} at a table, row or cell that does not exist in this document. The answer cannot be used.` };
    case "ASSIGN_WITHOUT_PLACEMENT": return { warning: true, short: "assigned without locations", full: "The model said assign but gave no location, so the answer cannot be used." };
    case "ASSIGN_WITHOUT_EVIDENCE": return { warning: true, short: "assigned without evidence", full: "The model assigned the rule to this row but cited no evidence." };
    case "SOURCE_OUTSIDE_DOCUMENT": return { warning: false, short: `source outside the document${named}`, full: `${names || "A parameter"} points at an object of another form, so the model gave no location for it. See "References into other forms" below for what the download does with it.` };
    case "LOW_CONFIDENCE": return { warning: false, short: "applied at LOW confidence", full: "The model assigned it with LOW confidence. It is applied, so check it before relying on it." };
    case "RULE_MAPPING_FLAG": return { warning: true, short: "rule type flagged in rule_mapping.json", full: "The rule type is marked FLAG in rule_mapping.json, so all its items are flagged." };
    case "RULE_MAPPING_SKIP": return { warning: true, short: "rule type skipped in rule_mapping.json", full: "The rule type is marked SKIP in rule_mapping.json, so it is left out of the .html file." };
    default: return { warning: true, short: text, full: text };
  }
}

// The filters and order survive a re-render of the same result.
const view = { resultKey: null, outcome: null, lane: null, agreement: null, query: "", order: "attention" };

/** Whether the model and deterministic engine put an item in the same locations. A signal only; it never changes application. */
export const AGREEMENT = {
  AGREE: { label: "Model agrees with Engine", tone: "green", help: "The model and deterministic engine put every parameter of this rule in the same table, row or cell locations." },
  DISAGREE: { label: "Differs", tone: "amber", help: "Both proposed placements, but chose different table, row or cell locations. Look at this item first." },
  LLM_ONLY: { label: "Model only", note: "no engine placement", tone: "neutral", help: "The model placed this rule; the engine proposed no placement for it, so there is nothing to compare." },
  ENGINE_ONLY: { label: "Engine only", note: "no model placement", tone: "blue", help: "The engine proposed a placement, but the model rejected the item or was unsure." },
  NONE: { label: "Neither placed", tone: "neutral", help: "Neither the engine nor the model proposed a placement for this rule, so there is nothing to compare." },
  NOT_COMPARED: { label: "Not compared", tone: "neutral", help: "Only pass 1 items are compared with the engine, so this item has no comparison." }
};
const AGREEMENT_ORDER = ["AGREE", "LLM_ONLY", "ENGINE_ONLY", "DISAGREE", "NONE", "NOT_COMPARED"];
// Chip order of the review groups; LANES.rank stays the "needs attention" row order.
const LANE_ORDER = ["ACCEPT_CANDIDATE", "QUICK_CHECK", "DECIDE", "EXTENSION_NOT_APPLIED", "FLAGGED", "ACCEPT_EXTENSION", "REVIEW_EXTENSION"];
const laneSlot = lane => { const i = LANE_ORDER.indexOf(lane); return i < 0 ? LANE_ORDER.length : i; };
const agreementOf = item => item.agreement || "NOT_COMPARED";

export function renderReview(app, el) {
  const { result, target } = app.state;
  const runId = app.state.mode === "dynamic" ? target?.dynamic?.runId : target?.runId;
  const resultKey = [app.state.title?.titleId, target?.code, app.state.mode, runId].join("|");
  if (view.resultKey !== resultKey) {
    Object.assign(view, { resultKey, outcome: null, lane: null, agreement: null, query: "", order: "attention" });
  }
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "STEP 2 OF 3" }), h("h2", { text: target ? `Review the result for ${target.code}` : "Review the result" })),
    result ? h("span", { class: "metric-chip", text: `${number(result.summary.items)} items`, title: "Items in the result: one per rule placement the run considered" }) : null);
  if (!result) {
    clear(el, heading, h("div", { class: "empty-state", text: "Assign rules first; the result appears here." }));
    return;
  }
  const { summary, items } = result;
  const by = summary.appliedByPass ?? {};
  const notApplied = summary.items - summary.applied;
  const counts = {};
  for (const item of items) {
    const laneCounts = counts[item.lane] ?? { total: 0, applied: 0, notApplied: 0 };
    laneCounts.total++;
    laneCounts[item.applied ? "applied" : "notApplied"]++;
    counts[item.lane] = laneCounts;
  }
  const appliedItems = items.filter(item => item.applied).length;
  const notAppliedItems = items.length - appliedItems;
  const agreements = {};
  for (const item of items) agreements[agreementOf(item)] = (agreements[agreementOf(item)] ?? 0) + 1;
  const hasComparedItems = items.some(item => item.agreement);
  const engineProposed = items.filter(item => item.pass !== "EXTENSION").length;
  const enginePlaced = items.filter(item => ["AGREE", "DISAGREE", "ENGINE_ONLY"].includes(item.agreement)).length;
  const engineLine = h("p", { class: "subtle", text: `Engine proposed ${number(engineProposed)} · placed ${number(enginePlaced)}`,
    title: "Proposed: the pass 1 items, one per KB rule instance the engine carried over from the KB source (placements the engine made only from a recipe are not items, so this can be lower than the Match count). Placed: those the engine also put at a table, row or cell (Model agrees with Engine, Differs and Engine only). Proposed but not placed: Model only and Neither placed. Pass 2 items are not engine proposals." });
  const showAgreementFilters = items.length > 0;
  const noFilter = () => view.outcome === null && view.lane === null && view.agreement === null && view.query.trim() === "";
  const resetButton = chip(null, `All items (${number(items.length)})`, noFilter(), () => { Object.assign(view, { outcome: null, lane: null, agreement: null, query: "" }); renderReview(app, el); }, "Clear the filter and the search text, and show all items");
  const outcomeChips = h("div", { class: "lane-bar outcome-bar" },
    chip("applied", `Applied (${number(appliedItems)})`, view.outcome === "applied", () => pick(app, el, "outcome", "applied"), "Show items included in the exported HTML"),
    chip("notApplied", `Not applied (${number(notAppliedItems)})`, view.outcome === "notApplied", () => pick(app, el, "outcome", "notApplied"), "Show items left out of the exported HTML"));
  const chips = h("div", { class: "lane-bar" },
    Object.keys(counts).sort((a, b) => laneSlot(a) - laneSlot(b)).map(lane => {
      const laneCounts = counts[lane];
      const label = LANES[lane]?.label ?? lane;
      const tip = `Show only this group. ${LANES[lane]?.help ?? ""}`.trim();
      return chip(lane, [h("span", { class: "lane-chip-label", text: `${label} (${number(laneCounts.total)})` }),
        h("small", { class: "lane-chip-meta", text: `${number(laneCounts.applied)} applied · ${number(laneCounts.notApplied)} not applied` })],
      view.lane === lane, () => pick(app, el, "lane", lane), tip, "group-chip");
    }));
  const agreementChips = showAgreementFilters ? h("div", { class: "lane-bar" },
    h("span", { class: "subtle", title: "Compares the model's placement locations with where the deterministic engine put the same rule. Pass 2 items are not compared. This signal does not change what is applied.", text: "Model vs. Engine:" }),
    AGREEMENT_ORDER.filter(a => agreements[a]).map(a => {
      const text = `${AGREEMENT[a].label} (${agreements[a]})`;
      const body = AGREEMENT[a].note ? [h("span", { class: "lane-chip-label", text }), h("small", { class: "lane-chip-meta", text: AGREEMENT[a].note })] : text;
      return chip(a, body, view.agreement === a, () => pick(app, el, "agreement", a), `Show only this group. ${AGREEMENT[a].help}`, "group-chip");
    })) : null;
  const search = h("input", { type: "search", placeholder: "Find a rule or item", value: view.query, "aria-label": "Find a rule or item", title: "Type part of a rule name, an item id or a rule id" });
  const order = h("select", { "aria-label": "Order", title: "Needs attention first lists flagged and undecided items before the accepted ones" },
    h("option", { value: "attention", selected: view.order === "attention" }, "Needs attention first"),
    h("option", { value: "item", selected: view.order === "item" }, "Item order"));
  const body = h("tbody");
  const shown = h("span", { class: "subtle" });
  const fill = () => {
    const rows = filtered(items);
    shown.textContent = `${number(rows.length)} of ${number(items.length)} shown`;
    resetButton.classList.toggle("active", noFilter());
    resetButton.setAttribute("aria-pressed", String(noFilter()));
    clear(body, rows.length ? rows.map(row) : h("tr", {}, h("td", { colspan: 8, class: "empty-cell", text: "Nothing matches the filter." })));
  };
  search.addEventListener("input", () => { view.query = search.value; fill(); });
  order.addEventListener("change", () => { view.order = order.value; fill(); });

  clear(el, heading,
    h("div", { class: "kpis" },
      kpi(number(summary.items), "items judged (pass 1 + pass 2)"), kpi(number(summary.applied), "applied (go into the .html file for later CMS import)"),
      kpi(`${number(by.PLACEMENT ?? 0)} + ${number(by.EXTENSION ?? 0)}`, "applied from pass 1 + pass 2"), kpi(number(notApplied), "not applied"),
      summary.lowConfidenceApplied ? kpi(number(summary.lowConfidenceApplied), "applied at LOW confidence (check these)") : null,
      hasComparedItems ? kpi(number(agreements.DISAGREE ?? 0), "differ from the engine") : null),
    hasComparedItems ? engineLine : null,
    h("p", { class: "subtle", text: "Pass 1 placements are applied when the model judged them usable. Pass 2 extensions are applied only at high confidence; the rest wait for a decision. This page is read only; nothing is changed here." }),
    how("review", "How to read this page", reviewDetails(result, LANES)),
    fileLocation(app, "result", "Result file"),
    h("div", { class: "lane-bar" }, resetButton),
    h("h3", { class: "review-filter-heading", text: "Outcome" }),
    outcomeChips,
    h("h3", { class: "review-filter-heading", text: "Review group" }),
    h("p", { class: "subtle lane-explainer", text: "A group explains why to review an item; it does not determine whether it is applied. Flagged means the decision was unusable, has a warning, or its rule type is marked FLAG. It may still be applied; unusable decisions are not. Pass 1 · MEDIUM/LOW means a lower-confidence assignment with no warning; missing source rules, mapping skips, or duplicates can still prevent application. Pass 2 · not assigned means pass 2 did not assign the rule to this row (rejected or unsure), so it is not applied." }),
    chips,
    agreementChips,
    h("div", { class: "review-tools" }, search, order, shown),
    h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
      h("thead", {}, h("tr", {}, ["Item", "Rule", "Pass", "Model", "Lane", "Model vs. Engine", "Applied", "Where"].map(t => h("th", { text: t, title: t === "Model vs. Engine" ? "Whether the deterministic engine put the rule in the same table, row or cell locations as the model" : null })))), body)),
    suggestionsPanel(result, app.state.progress?.passes?.SUGGESTION),
    markupPanel(result),
    coveragePanel(result),
    foreignPanel(result));
  fill();
}

/** Input cells the markup pass found that no applied rule touches, in tables an applied rule touches: a gap to look at, for example a missing unanswered-question rule. */
function coveragePanel(result) {
  const list = result.inputCellsWithoutRule ?? [];
  if (!result.markup || !list.length) return null;
  const rows = list.map(c => h("tr", {}, h("td", { text: `T${c.T} R${c.R} C${c.C}` }), h("td", { text: KIND_WORD[c.kind] ?? c.kind }),
    h("td", {}, badge(String(c.confidence ?? "").toLowerCase(), CONFIDENCE_TONE[c.confidence] ?? "neutral")),
    h("td", { text: c.controlApplied ? "control applied" : "control for review" })));
  return h("details", { class: "suggestions", open: false },
    h("summary", { text: `Input cells with no rule (${number(list.length)})`,
      title: "Cells where the markup pass found an input control and no applied rule touches the cell, its row, its column or its table" }),
    h("p", { class: "subtle", text: "Advisory only. A cell may need no rule; look at the ones that are questions to answer, for example where the document asks for an unanswered-question diagnostic." }),
    h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
      h("thead", {}, h("tr", {}, ["Cell", "Kind", "Confidence", "Control"].map(t => h("th", { text: t })))), h("tbody", {}, rows))));
}

const KIND_WORD = { TEXT: "Text", NUMBER: "Number", NUMBER_CURRENCY: "Amount", NUMBER_PERCENTAGE: "Percentage", DATE: "Date", SIGNOFF: "Sign-off",
  TARGET: "Target", TARGET_DRILL: "Target with drill-down", SELECT: "Drop-down" };
const MARKUP_REASON = { FLAGGED: "The entry breaks a rule (see the flags)", BELOW_POLICY: "Below the confidence policy", PARENT_NOT_APPLIED: "Its parent row was not applied",
  LEVEL_INCONSISTENT: "Its level does not fit its parent",
  DUPLICATE: "Another entry already covers this cell or row" };
const MARKUP_FLAG = { OUT_OF_WINDOW: "outside the rows judged", HEADER_ROW: "on a header row", INVALID_CELL: "no such cell", CELL_HAS_TEXT: "the cell shows text",
  UNKNOWN_KIND: "unknown kind", BAD_CLONE_FROM: "no usable KB drop-down to copy", CLONE_FROM_NOT_ALLOWED: "copy source given for a kind that has no list",
  DUPLICATE_CELL: "cell given twice", KIND_DIFFERS_FROM_KB: "differs from the KB kind", BAD_CONFIDENCE: "no valid confidence", DUPLICATE_ROW: "row given twice",
  BAD_PARENT: "the parent is not an earlier row", PARENT_IS_HEADER: "the parent is a header row", LEVEL_MISMATCH: "the level does not fit the parent" };

const flagText = flags => (flags ?? []).map(f => { const [code, ...rest] = String(f).split(" "); return (MARKUP_FLAG[code] ?? code) + (rest.length ? ` (${rest.join(" ")})` : ""); }).join("; ");

/** Controls and child rows of pass 4: what was applied (it goes into the .html file) and what is left for the reviewer, with the reason. */
function markupPanel(result) {
  const markup = result.markup;
  if (!markup) return null;
  const s = result.summary ?? {};
  const controls = markup.controls ?? [];
  const rows = markup.hierarchy ?? [];
  const open = controls.filter(c => !c.applied).length + rows.filter(r => !r.applied).length;
  const policy = markup.policy ?? {};
  const status = e => (e.applied ? badge("applied", "green") : badge("for review", "amber", MARKUP_REASON[e.reason] ?? e.reason));
  const note = e => [e.applied ? null : h("small", { class: "block subtle", text: MARKUP_REASON[e.reason] ?? e.reason }),
    e.flags?.length ? h("small", { class: "block subtle", text: "Flags: " + flagText(e.flags) }) : null,
    e.evidence?.length ? h("small", { class: "block subtle", text: "Evidence: " + e.evidence.join(" · ") }) : null];
  const controlRow = c => h("tr", {}, h("td", { text: `T${c.T} R${c.R} C${c.C}` }), h("td", { text: KIND_WORD[c.kind] ?? c.kind }),
    h("td", {}, badge(String(c.confidence ?? "").toLowerCase(), CONFIDENCE_TONE[c.confidence] ?? "neutral")), h("td", {}, status(c)), h("td", {}, note(c)));
  const rowRow = r => h("tr", {}, h("td", { text: `T${r.T} R${r.R}` }), h("td", { text: `child of R${r.parentR}, level ${r.level}` }),
    h("td", {}, badge(String(r.confidence ?? "").toLowerCase(), CONFIDENCE_TONE[r.confidence] ?? "neutral")), h("td", {}, status(r)), h("td", {}, note(r)));
  const table = (heads, body) => h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
    h("thead", {}, h("tr", {}, heads.map(t => h("th", { text: t })))), h("tbody", {}, body)));
  const section = (title, list, rowOf, heads) => {
    if (!list.length) return null;
    const review = list.filter(e => !e.applied);
    const applied = list.filter(e => e.applied);
    return h("div", {}, h("h4", { text: `${title} (${number(applied.length)} applied, ${number(review.length)} for review)` }),
      review.length ? table(heads, review.map(rowOf)) : h("p", { class: "subtle", text: "Nothing is left for review." }),
      applied.length ? h("details", { class: "how" }, h("summary", { text: `Applied (${number(applied.length)})` }), table(heads, applied.map(rowOf))) : null);
  };
  return h("details", { class: "suggestions", open: open > 0 },
    h("summary", { text: `Controls and child rows (${number(s.markupControlsApplied ?? 0)} + ${number(s.markupRowsApplied ?? 0)} applied, ${number(open)} for review)`,
      title: "Proposed by a fourth model pass: the input controls and the row hierarchy of the document" }),
    h("p", { class: "subtle", text: `Controls are applied at ${policy.controlsConfidence ?? "HIGH"} confidence and child rows at ${policy.hierarchyConfidence ?? "HIGH"}. `
      + "Applied entries go into the .html file (a control only in an empty cell). The others are not written; decide them in your own review." }),
    section("Controls", controls, controlRow, ["Cell", "Kind", "Confidence", "Status", "Why"]),
    section("Child rows", rows, rowRow, ["Row", "Hierarchy", "Confidence", "Status", "Why"]));
}

const FOREIGN_STATUS = {
  RESOLVED: { label: "moved to the new edition", tone: "green", why: "The same cell was found in this title's document for that form" },
  LOW_SCORE: { label: "kept as in the KB", tone: "amber", why: "A cell was found but the match is too weak to trust" },
  AMBIGUOUS: { label: "kept as in the KB", tone: "amber", why: "More than one document of this title descends from that form" },
  NOT_ALIGNED: { label: "kept as in the KB", tone: "amber", why: "The new edition has no matching cell, or could not be read" },
  NO_SIBLING: { label: "kept as in the KB", tone: "amber", why: "No document of this title descends from that form" },
  NOT_IN_KB: { label: "kept as in the KB", tone: "amber", why: "The referenced object is not in the KB build" }
};

/** Rule parameters that point into another form: where the matcher found the same cell in this title, or why it did not. */
function foreignPanel(result) {
  const refs = result.foreignReferences ?? [];
  if (!refs.length) return null;
  const groups = new Map();
  for (const r of refs) {
    const key = `${r.kbFormCode ?? "?"}|${r.status}|${r.siblingCode ?? ""}`;
    const g = groups.get(key) ?? { form: r.kbFormCode ?? "unknown form", status: r.status, sibling: r.siblingCode, count: 0, roles: new Set(), minScore: null, detail: r.detail };
    g.count++;
    (r.roles ?? []).forEach(role => g.roles.add(role));
    if (typeof r.score === "number") g.minScore = g.minScore === null ? r.score : Math.min(g.minScore, r.score);
    groups.set(key, g);
  }
  const resolved = refs.filter(r => r.status === "RESOLVED").length;
  const rows = [...groups.values()].sort((a, b) => (a.status === "RESOLVED") - (b.status === "RESOLVED") || a.form.localeCompare(b.form)).map(g => {
    const info = FOREIGN_STATUS[g.status] ?? { label: g.status, tone: "neutral", why: g.detail ?? "" };
    return h("tr", {}, h("td", { text: g.form }), h("td", { text: g.sibling ?? "—" }), h("td", { text: number(g.count) }), h("td", { text: [...g.roles].join(", ") }),
      h("td", {}, badge(info.label, info.tone, info.why)),
      h("td", {}, h("small", { class: "block subtle", text: g.detail ?? info.why }), g.minScore === null ? null : h("small", { class: "block subtle", text: `lowest match score ${g.minScore.toFixed(2)}` })));
  });
  return h("details", { class: "suggestions", open: resolved < refs.length },
    h("summary", { text: `References into other forms (${number(resolved)} of ${number(refs.length)} moved to this title's new edition)`,
      title: "Rule parameters whose KB rule points at a cell of another form. A moved one names the same cell in this title's document for that form." }),
    h("p", { class: "subtle", text: "A reference is moved only when the title has exactly one document whose KB source is the referenced form and its table and cell match with a high score. Every other reference keeps the KB's reference, which names an object of the earlier edition: check it in the CMS." }),
    h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
      h("thead", {}, h("tr", {}, ["KB form", "Title document", "References", "Roles", "Result", "Why"].map(t => h("th", { text: t })))), h("tbody", {}, rows))));
}

const CONFIDENCE_TONE = { HIGH: "green", MEDIUM: "blue", LOW: "neutral" };

/** Rule types the main path did not use, for the reviewer only: they are never applied and never go into the CMS file. */
function suggestionsPanel(result, pass) {
  const list = result.suggestions ?? [];
  const left = result.suggestionsLeftOut ?? [];
  if (!result.suggestionJobId && !list.length) return null;
  const filters = result.suggestionFilters ?? {};
  const rows = list.map(s => h("tr", {},
    h("td", { text: `T${s.table}`, title: "The table the suggestion is about" }),
    h("td", {}, h("strong", { text: s.ruleName }), h("small", { class: "block rule-id", text: s.ruleId })),
    h("td", {}, badge(String(s.confidence ?? "").toLowerCase(), CONFIDENCE_TONE[s.confidence] ?? "neutral")),
    h("td", {}, s.rationale ? h("p", { text: s.rationale }) : null,
      s.evidence?.length ? h("small", { class: "block subtle", text: "Evidence: " + s.evidence.join(" · ") }) : null,
      s.flags?.length ? h("small", { class: "block subtle", text: "Flags: " + s.flags.join(", ") }) : null)));
  const shortlist = pass?.rulesOffered ? ` with a shortlist of ${pass.rulesOffered} rule types` : " with a shortlist of rule types";
  const rated = filters.commentGate ? "those rated high or medium, and the rarely used ones, which are kept only when they quote an author comment" : "those rated high or medium";
  const equivalents = filters.familyPairs ? "A rule already placed on a table, or an equivalent one, is not suggested for that table again." : "A rule already placed on a table is not suggested for that table again.";
  return h("details", { class: "suggestions", open: list.length > 0 },
    h("summary", { text: `Other rule types to consider (${number(list.length)})`, title: "Suggested by a third model pass; for the reviewer only" }),
    h("p", { class: "subtle", text: `Advisory only. The model read each table of the document${shortlist}: ${rated}. ${equivalents} Nothing here is applied or exported; decide in your own review.` }),
    list.length
      ? h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
        h("thead", {}, h("tr", {}, ["Table", "Rule type", "Confidence", "Why"].map(t => h("th", { text: t })))), h("tbody", {}, rows)))
      : h("p", { class: "subtle", text: "The model found no other rule type that may apply." }),
    leftOutBox(left));
}

/** What the model suggested and the program did not keep, each with the reason, so a reviewer can disagree. */
function leftOutBox(left) {
  if (!left.length) return null;
  const why = s => (s.reason === "FAMILY_COVERED" ? `${s.ruleName} is covered by ${s.coveredBy}, already placed on this table` : LEFT_OUT_REASON[s.reason] ?? s.reason);
  return h("details", { class: "how left-out" },
    h("summary", { text: `Left out (${number(left.length)})`, title: "Suggestions the model made that the program did not keep" }),
    h("p", { class: "subtle", text: "The model suggested these, but the program did not keep them. The reason is in the last column; the model's own reason and evidence are shown so you can disagree." }),
    h("div", { class: "table-wrap" }, h("table", { class: "review-table" },
      h("thead", {}, h("tr", {}, ["Table", "Rule type", "Why it was left out", "The model's reason"].map(t => h("th", { text: t })))),
      h("tbody", {}, left.map(s => h("tr", {},
        h("td", { text: `T${s.table}` }),
        h("td", {}, h("strong", { text: s.ruleName }), h("small", { class: "block rule-id", text: s.ruleId })),
        h("td", { text: why(s) }),
        h("td", {}, s.rationale ? h("p", { text: s.rationale }) : null,
          s.evidence?.length ? h("small", { class: "block subtle", text: "Evidence: " + s.evidence.join(" · ") }) : null)))))));
}

function filtered(items) {
  const q = view.query.trim().toLowerCase();
  const rows = items.filter(i => (view.lane === null || i.lane === view.lane)
    && (view.outcome === null || i.applied === (view.outcome === "applied"))
    && (view.agreement === null || agreementOf(i) === view.agreement)
    && (!q || `${i.ruleName} ${i.itemId} ${i.ruleId}`.toLowerCase().includes(q)));
  if (view.order === "attention") rows.sort((a, b) => attention(a) - attention(b));
  return rows;
}

/** A difference from the engine comes right after the flagged items; then the lanes in their order. */
const attention = item => (item.agreement === "DISAGREE" ? 0.5 : LANES[item.lane]?.rank ?? 9);

function pick(app, el, field, value) {
  Object.assign(view, { outcome: null, lane: null, agreement: null, [field]: value });
  renderReview(app, el);
}

const chip = (lane, text, active, onclick, tip, extraClass = "") => h("button", { type: "button", class: "lane-chip" + (extraClass ? " " + extraClass : "") + (active ? " active" : ""), title: tip, "aria-pressed": String(active), onclick }, text);
const kpi = (value, label) => h("div", { class: "kpi" }, h("strong", { text: value }), h("span", { text: label }));

function row(item) {
  const lane = LANES[item.lane];
  const where = [...new Set(item.placements.map(place))];
  const notes = (item.flags ?? []).map(f => describeFlag(item, f));
  return h("tr", {},
    h("td", {}, h("code", { text: item.itemId })),
    h("td", {}, h("details", {},
      h("summary", { text: item.ruleName, title: "Show the model's reason, any flags and the rule id" }),
      h("div", { class: "item-detail" },
        item.rationale ? h("p", { text: item.rationale }) : null,
        item.flags?.length ? h("div", { title: "Codes: " + item.flags.join(", ") },
          notes.filter(n => n.warning).length ? h("div", {}, h("strong", { text: "Warnings:" }), h("ul", {}, notes.filter(n => n.warning).map(n => h("li", { text: n.full })))) : null,
          notes.filter(n => !n.warning).length ? h("div", {}, h("strong", { text: "Notes:" }), h("ul", {}, notes.filter(n => !n.warning).map(n => h("li", { text: n.full })))) : null) : null,
        item.exampleItemId ? h("p", { class: "subtle", text: `Uses the cell pattern of the placement ${item.exampleItemId}.` }) : null,
        item.duplicateOf ? h("p", { class: "subtle", text: `Repeats ${item.duplicateOf}.` }) : null,
        item.engine?.length ? h("p", { class: "subtle", text: "The engine put it at " + item.engine.map(e => `${e.role}: ${place(e)}`).join(" · ") + "." }) : null,
        h("p", { class: "rule-id", text: item.ruleId })))),
    h("td", { text: item.pass === "EXTENSION" ? "Pass 2" : "Pass 1" }),
    h("td", {}, item.verdict.toLowerCase(), item.confidence ? h("small", { class: "block", text: item.confidence.toLowerCase() }) : null),
    h("td", {}, badge(lane?.label ?? item.lane, lane?.tone ?? "neutral", lane?.help),
      notes.map(n => h("small", { class: "block subtle", title: n.full, text: `${n.warning ? "warning" : "note"}: ${n.short}` }))),
    h("td", {}, item.agreement ? badge(AGREEMENT[item.agreement]?.label ?? item.agreement, AGREEMENT[item.agreement]?.tone ?? "neutral", AGREEMENT[item.agreement]?.help) : h("span", { class: "subtle", title: AGREEMENT.NOT_COMPARED.help, text: "n/a" })),
    h("td", {}, item.applied ? badge("applied", "green", "This item goes into the .html file for later CMS import") : badge("not applied", "neutral", "This item is left out of the .html file; the reason is shown under it"),
      !item.applied && item.reason ? h("small", { class: "block", text: REASONS[item.reason] ?? item.reason }) : null),
    h("td", { text: where.join(" · ") || "—" }));
}
