// "How this works" blocks: a collapsed explanation that uses the numbers of the run on screen.
import { h, number } from "./dom.js";

// Whether each block is open survives the redraws of the page; the key names the block.
const opened = new Map();

/** A collapsed block with the given paragraphs (strings or elements); empty entries are left out. */
export function how(key, summary, ...paragraphs) {
  const block = h("details", { class: "how", open: opened.get(key) === true },
    h("summary", { text: summary }),
    paragraphs.flat().filter(Boolean).map(p => (typeof p === "string" ? h("p", { text: p }) : p)));
  block.addEventListener("toggle", () => opened.set(key, block.open));
  return block;
}

export const plural = (n, one, many) => `${number(n)} ${n === 1 ? one : many}`;
const percentOf = share => `${Math.round(100 * share)}%`;

/** Why pass 3 left a suggestion out, in words; the keys are the reasons the assigner stores. */
export const LEFT_OUT_REASON = {
  FAMILY_COVERED: "covered by an equivalent rule type already placed on that table",
  ALREADY_PLACED: "already placed on that table",
  NO_COMMENT_EVIDENCE: "without a quote from an author comment"
};

/** "3 more were left out: 2 covered by ..., 1 without ..."; null when nothing was left out or the run kept no record. */
export function leftOutLine(counts) {
  const parts = Object.entries(counts ?? {}).filter(([, n]) => n > 0).map(([reason, n]) => `${number(n)} ${LEFT_OUT_REASON[reason] ?? reason}`);
  const total = Object.values(counts ?? {}).reduce((sum, n) => sum + n, 0);
  return total > 0 ? `${number(total)} more ${total === 1 ? "was" : "were"} left out: ${parts.join(", ")}.` : null;
}

/** Why pass 2 had nothing to do, from the program's check of this document; null when the run kept no such record. */
export function extensionSkipText(screening) {
  if (!screening) return "No row qualified for the extension check, so the model was not called.";
  if (screening.ruleGroups === 0) {
    return "None of the rules the model accepted sat on a single row, so there was nothing to extend and the model was not called.";
  }
  return `None of the ${plural(screening.ruleGroups, "rule", "rules")} passed the check (${number(screening.tooFewKbRows)} used on too few KB rows, ${number(screening.tooSparse)} not on enough of their KB table's rows), so the model was not called.`;
}

/** One line on how the markup entries were applied in this result; null when the run has no markup pass. */
function markupPolicyLine(result) {
  const markup = result?.markup;
  if (!markup) return null;
  const s = result.summary ?? {};
  return `Markup (pass 4): controls at ${markup.policy?.controlsConfidence ?? "HIGH"} and child rows at ${markup.policy?.hierarchyConfidence ?? "HIGH"} confidence: `
    + `${plural(s.markupControlsApplied ?? 0, "control", "controls")} and ${plural(s.markupRowsApplied ?? 0, "child row", "child rows")} applied, `
    + `${number((s.markupControlsForReview ?? 0) + (s.markupRowsForReview ?? 0))} left for review.`;
}

/** The terms used on the Assign page, in plain words. */
export const GLOSSARY = [
  "KB source: the existing document in the Knowledge Base whose rules are the starting point for this document.",
  "Rule type: a kind of CMS rule from the rule catalog, for example Sign Off Missing. A rule instance is one use of it on a form.",
  "Engine: the Studio's own matching program, which uses no model. It makes the Match records and is later compared with the model's placements by table, row or cell location.",
  "Placement: one rule instance of the KB source that is a candidate for this document. Match records, for each of its parameters, the table, row and cell in the KB source, and its own guess of the matching table, row and cell in this document. The model is shown only the KB side.",
  "Pass: one round of model work. Pass 1 judges the placements, pass 2 looks for more rows, pass 3 suggests other rule types, pass 4 decides which empty cells get an input control and which rows are child rows.",
  "Control: an input in a cell (text, number, date, sign-off, target, drop-down). Hierarchy: a child row belongs to a parent row above it; rules that copy answers to children follow it. Both are applied from pass 4: controls when the model is highly or medium confident (the option can be unticked for a run to keep controls at high), child rows only when it is highly confident; the rest are listed for review.",
  "Packet: one request to the model, carrying a group of items and everything it needs to decide them.",
  "Suggestion: a pass 3 idea for another rule type. Advice only. Equivalent rule types do the same job (for example a cell-level rule and its table-level version); one is not suggested where the other is already placed. A suggestion the program did not keep is listed under Left out with its reason.",
  "Debug box: under each model stage, every request sent to the model and every answer that came back, packet by packet, with each retry. Rule card examples (Manage Instructions) reach the model only for the cards you tick.",
  "Confidence: how sure the model says it is: high, medium or low.",
  "Applied: the item goes into the .html file for later CMS import. Lane: the review group an item falls into (Review step)."
];

/** The paragraphs that explain one stage of "Assign rules"; ctx has the progress, the result and the extension check. */
export function stageDetails(key, ctx) {
  const { passes, result, screening } = ctx;
  const place = passes.PLACEMENT;
  const summary = result?.summary;
  const lanes = summary?.byLane ?? {};
  if (key === "match") {
    return ["Input: the KB source you confirmed in Target Title Setup. The program reads every rule instance of that KB document, with its ordered parameters. A parameter points at an object (a cell, a row, a table, an input control and so on), or holds a fixed value, an empty value or a reference to another form.",
      "Tables: it aligns this document's tables with the KB source's tables, one to one, in document order; a table can stay without a partner. A pair is scored from the table structure (40%), the header row (25%), the input controls (15%; left out, with the other parts scaled up, when this document has none), the heading hierarchy (10%) and the text (10%). A pair below 45% is never used. A table counts as matched at 90% or more with at least 8 points between it and the next KB table (both limits are settings), or when the two shapes are identical. Between 70% and that it is ambiguous and goes to review; below 70% there is no match.",
      "Rows and cells: inside a paired table, the rows are paired in order (a pair needs at least 38%), then the cells of each paired row (at least 34%). Each KB row and cell is used once.",
      "Parameters: for each parameter of a KB rule instance, the program records the matching object in this document. Fixed values, empty values and references to other forms are carried over unchanged. A parameter with no counterpart is marked missing. An input control that this document lacks is marked \"control creation required\" when the object it sits on was mapped.",
      "Result: one record per KB rule instance in the run database, with its parameter mappings and the checks it passed (parent table matched, all parameters mapped, controls, support from other KB documents, rule eligibility). The program labels each record VALIDATED_TRANSFER, HUMAN_REVIEW or ABSTAIN. The label filters nothing: every record that comes from the KB source goes to pass 1.",
      "Template records: for a table with no usable counterpart in the KB source, Match also stores records taken from other KB documents with the same table shape. Pass 1 skips them and they are never exported.",
      place ? `This document: ${plural(place.items, "placement goes", "placements go")} to pass 1.` : null,
      "What the model is shown later: the KB rule instance and its table, row and cell in the KB source, not the cells the program chose in this document. Those cells are kept only to compare with the model's choice afterwards (Model vs. Engine column in the Review step).",
      "Cost: no model call and no answer key. This stage writes only to the run database and usually takes a few seconds.",
      "Why it is needed: it gives pass 1 a bounded list of the KB source's own rule instances to decide, instead of asking the model to find rules in the whole catalog. The exported rule is that same KB rule instance with its object and form references replaced by ids from this document."];
  }
  if (key === "judge") {
    return ["What a packet holds: up to 40 placements that start in the same KB table, and at most about 120,000 characters (a larger group is halved, down to a single placement). For each parameter that points at a location it holds the KB row, the cell text (cut at 400 characters), the input control and up to two comments of the KB source; a fixed or empty value has no location. It also holds all tables of this document, this document's comments and, for each rule type, its definition and guidance card (what it is for, when not to use it).",
      "What the model answers, for each placement: ASSIGN with a table, row and cell in this document for each parameter that points at a location (a row needs no cell, a column no row, a table neither), or REJECT, or UNCERTAIN. It also gives a confidence (HIGH, MEDIUM or LOW) and a reason. The model chooses the cells itself; it never sees the cells the program chose. An answer that covers only some parameters is kept, with a warning.",
      "The rule definitions also carry the examples of the cards you ticked. Examples teach the model local conventions, but the model may copy them too closely; compare with a run without examples before relying on them.",
      place ? `The ${plural(place.items, "placement", "placements")} went to the model in ${plural(place.chunksTotal, "packet", "packets")}. A packet is sent as one model call; a retry or a split adds calls.`
        : "The placements go to the model in packets. A packet is sent as one model call; a retry or a split adds calls.",
      "The Debug box below lists every packet with its tries. Request shows what was sent (the system message, the packet and the answer format) and Response shows the raw answer, so you can check a decision against what the model was given.",
      "Packets run in parallel, up to the number of workers set for the run. A failing packet is retried up to 5 times, then split in two, at most twice. Placements that the model adds under \"additional placements\" stay in the stored answer and are not used.",
      "A decision cannot be used when it names a parameter that does not exist, names a cell that does not exist, is ASSIGN without any placement, or gives placements for REJECT or UNCERTAIN.",
      "What happens next, by lane:",
      h("p", { class: "how-line", text: "ASSIGN, usable, no warning: HIGH confidence is \"Pass 1 · HIGH, no warning\", MEDIUM or LOW is \"Pass 1 · MEDIUM/LOW, no warning\". Both are applied, unless a check under Consolidate stops them (no KB rule, a rule-mapping SKIP, a repeat)." }),
      h("p", { class: "how-line", text: "REJECT or UNCERTAIN: \"Pass 1 · rejected or unsure\", not applied." }),
      h("p", { class: "how-line", text: "Cannot be used: \"Flagged\", not applied." }),
      h("p", { class: "how-line", text: "ASSIGN, usable, with a warning other than SOURCE_OUTSIDE_DOCUMENT (for example some parameters got no cell): \"Flagged\", but still applied." }),
      "Also not applied: a placement whose KB source rule cannot be found, and a second placement of the same rule type on the same cells and with the same input values and sources in other forms (the one with the higher confidence stays).",
      summary ? `In this result ${number(summary.applied)} of ${plural(summary.items, "item is", "items are")} applied${lanes.DECIDE ? `, ${number(lanes.DECIDE)} need a decision` : ""}${lanes.FLAGGED ? `, ${number(lanes.FLAGGED)} are flagged` : ""}.` : null];
  }
  if (key === "extend") {
    const lines = ["Pass 1 only decides the placements that Match produced. This pass asks one narrower question: if the KB source has a rule on almost every row of a table, does the same rule belong on the other rows of this document's table?",
      "The program, not the model, decides whether there is anything to ask. It works in three steps:",
      "1. It takes the placements that the model assigned in pass 1, that can be used, that have every parameter in one table and one row, and that name a cell. It groups them by rule type and table of this document.",
      `2. For each group it looks at the KB table that most of those placements came from. That table needs at least 2 rows, and the rule must be on at least ${screening?.minKbRows ?? 3} of them and on at least ${percentOf(screening?.density ?? 0.9)} of its body rows (the header row is not counted).`,
      "3. Every non-blank row of this document's table, except the first row, that does not already have the rule from pass 1 becomes a candidate row."];
    if (screening) {
      lines.push(`This document: ${plural(screening.acceptedPlacements, "accepted placement", "accepted placements")}, ${number(screening.singleRowPlacements)} of them on a single row, making ${plural(screening.ruleGroups, "group", "groups")} to check. `
        + `${number(screening.qualifiedGroups)} passed; ${number(screening.tooFewKbRows)} had the rule on too few KB rows, ${number(screening.tooSparse)} on too small a share of their KB table, ${number(screening.noKbTable + screening.noTargetTable)} had no table to compare. `
        + `${plural(screening.candidateRows, "row", "rows")} became candidates (${number(screening.rowsAlreadyPlacedOrBlank)} rows were skipped because they already had the rule or were blank).`);
    }
    lines.push("A packet holds up to 80 candidate rows, each with its row text, up to 3 example rows from pass 1, the rule definition and this document's comments. With no candidate row the model is not called.",
      "The rule definition is the same one pass 1 used, so it carries the examples of the cards you ticked. The Debug box below shows each request and answer.",
      "An extension is applied (\"Pass 2 · accepted\") when the model answers ASSIGN with HIGH confidence and no warning, and a pass 1 placement of the same rule type on one of the example rows is found, because that placement supplies the KB rule instance. Any other ASSIGN waits for your decision as \"Pass 2 · needs review\" (not applied). Any other answer is \"Pass 2 · not assigned\". The rule mapping and the duplicate check under Consolidate can still stop or flag an extension.");
    return lines;
  }
  if (key === "suggest") {
    const s = passes.SUGGESTION;
    return ["Passes 1 and 2 only reproduce what the KB source did. This pass is a second opinion: it looks for rule types that the KB source never used on this document. It is advisory only.",
      s?.rulesOffered ? `It does not search the whole catalog. The model was shown a shortlist of ${plural(s.rulesOffered, "rule type", "rule types")}.` : "It does not search the whole catalog. The model is shown a shortlist of rule types.",
      "The shortlist is built from the rule cards: only cards rated HIGH or MEDIUM are kept (cards without a rating are left out). Every table gets the whole shortlist. The packet also lists, for each table, the rules that pass 1 or pass 2 placed on it, and those are not suggested for that table again; a rule placed on another table can still be suggested.",
      "The rating is not a human opinion and does not depend on this document. A script (tools/build_llm_context_cards.py) set it when the rule cards were generated, by counting the rule type's instances in the KB build: HIGH means at least 20 instances in at least 3 documents; MEDIUM at least 5 instances in at least 2 documents; LOW anything less; NONE no instance in the KB at all (a rule type that is new to the catalog). LOW and NONE rule types are not offered in a normal run, because there is too little evidence of how they are used. A run made with the option for rarely used rule types also offers them, but then a suggestion for one of them is kept only when its evidence quotes a comment of this document.",
      "A packet holds up to 12 tables (or about 120,000 characters; one large table is never split). For each table it holds the table text, its kind and row types, the rule types already assigned in it, this document's comments, and the shortlist with the purpose of each rule type.",
      "Some rule types do the same job as another one (for example a table-level version of a cell-level rule). When one of them is already placed on a table, its partner is listed for that table as covered and is not suggested for it. A suggestion that is dropped for this reason, or for lacking a comment quote, is not lost: it is listed under \"Left out\" in the Review step with the reason.",
      result?.suggestionFilters?.commentGate ? "This run also offered the rarely used rule types, and kept their suggestions only when they quoted a comment." : null,
      result?.suggestionFilters?.familyPairs ? `This run applied ${plural(result.suggestionFilters.familyPairs, "pair", "pairs")} of equivalent rule types.` : null,
      "For each table the model is asked for at most 3 suggestions, each with a confidence and its evidence (cell coordinates or a quoted comment), or none. A suggestion beyond the third is kept, with a warning.",
      "The shortlist uses only the purpose line and the first guidance line of each card, so card examples do not reach this pass. The Debug box below shows each request and answer.",
      s ? `${plural(s.items, "table was", "tables were")} read in ${plural(s.chunksTotal, "packet", "packets")}${summary ? `, and ${plural(summary.suggestions ?? 0, "suggestion", "suggestions")} came back` : ""}.` : null,
      "It runs after pass 2 because it reads the results of pass 1 and pass 2 to know which rule types were already judged. Suggestions are for your review only; they are never applied or exported. If this step fails, the job goes on without suggestions."];
  }
  if (key === "markup") {
    const m = passes.MARKUP;
    const policy = result?.markup?.policy;
    return ["Passes 1 and 2 place the rules, but the cells a rule uses also need an input control, and some rows are children of another row (a follow-up question under its question). This pass decides both, from the pattern in the KB source's tables.",
      "The program decides what to ask. Only tables that have an applied placement are read. A window is up to 80 rows of a table; rows before the window go along as context. The packet holds this document's rows, the rules placed in the window with the KB cell each came from and the kind of its control, up to three KB tables with the control kind of every cell and the level and parent of every row, and the document's comments.",
      "The model answers with controls (row, cell, kind: text, number, amount, percentage, date, sign-off, target, drill-down target or drop-down) and child rows (row, parent row, level), each with a confidence and evidence. It never writes a drop-down list: it names the KB drop-down to copy, and the program copies it with its options.",
      "An entry cannot be used when it puts a control on a header row or on a cell that shows text, copies a drop-down that is not in the KB source, differs from the KB's kind for a cell a rule uses, gives a parent that is not an earlier row (or is a header row), or gives a level other than its parent's plus one.",
      "Controls are applied when the answer can be used and is HIGH or MEDIUM confidence (untick the option to apply only HIGH for a run); child rows only at HIGH, because a wrong parent changes how rules cascade. A child row also needs its parent row to be applied (or to be a top-level row) and a consistent level. Everything else is kept for your review, with the reason.",
      policy ? `This run applied controls at ${policy.controlsConfidence} and child rows at ${policy.hierarchyConfidence}.` : null,
      m ? `${plural(m.items, "table window was", "table windows were")} read in ${plural(m.chunksTotal, "packet", "packets")}.` : null,
      "The .html file gets the applied controls (only in empty cells) and the applied child rows (their parent and level). If this step fails, the job goes on without controls and child rows."];
  }
  return ["Input: the latest finished pass 1 job of this run, and the pass 2, pass 3 and pass 4 jobs linked to it.",
    "For each item the program sets a lane and decides whether it is applied, using the rules described under Judge and Extend. It adds three more rules:",
    h("p", { class: "how-line", text: "Rule mapping (rule_mapping.json): a short list, kept by the team, of rule types to FLAG (lane \"Flagged\"; an item that would be applied stays applied) or SKIP (left out of the .html file). It applies to pass 1 and pass 2 items. It was made for rule types that the KB history uses but the rule catalog did not list; check the file for its current entries." }),
    h("p", { class: "how-line", text: "Duplicates: a second item of the same rule type on the same cells and with the same input values and sources is not applied (reason DUPLICATE_PLACEMENT); the higher confidence stays." }),
    h("p", { class: "how-line", text: "No source rule: a pass 1 item whose KB rule instance cannot be found is not applied (reason NO_SOURCE_RULE)." }),
    "Engine comparison: each pass 1 item is compared with the table, row or cell locations the program chose in Match (Model agrees with Engine, Differs, Model only (no engine placement), Engine only, Neither placed); pass 2 items are Not compared. It never changes what is applied.",
    markupPolicyLine(result),
    summary ? `Result: ${plural(summary.items, "item", "items")}, ${number(summary.applied)} applied (${number(summary.appliedByPass?.PLACEMENT ?? 0)} from pass 1, ${number(summary.appliedByPass?.EXTENSION ?? 0)} from pass 2).` : null,
    "It writes the result file that the review page reads, and stores a copy of the KB rule of every applied item, and of the KB drop-downs that applied controls copy, in the run database, so the .html file can be made without the KB. The .html file is made from the same result, so what you review is what is exported. The suggestions are listed apart from the items."];
}

/** Set Up step 2: how the KB source is ranked; decision is the stored ranking, or null before the first one. */
export function sourceDetails(decision) {
  const candidates = decision?.candidates ?? [];
  const top = candidates[0];
  return ["The KB source is the existing document in the Knowledge Base whose rules this document starts from. The Studio ranks every document of the KB build as a possible source.",
    "Score of a KB document: the program pairs this document's tables with the KB document's tables, one to one, best pair first. A pair is scored from the word overlap of the table text (58%), how closely the number of rows, columns and cells agree (32%) and the number of input controls (10%, left out when this document has none). A pair below 45% does not count as matched, but its score still enters the average. The overall score is 0.85 x the average pair score + 0.15 x the share of pairs at 45% or more.",
    "Then the score is set by how the KB document relates to this one. Same form code: 55% of the structural score above + 35 points, + 10 points if it is in the preferred title (\"Compilations\", from parent_ranking.json), else + 5. A business-equivalent form listed in parent_ranking.json (marked as needing an analyst's check): 70% of the structural score + 20 points, + 10 or 5 as above. Any other document: 88% of the structural score + 8 points for the preferred title + 4 points for the same family prefix.",
    top ? `This document: ${plural(candidates.length, "KB document was", "KB documents were")} ranked; the best is ${top.formCode} at ${percentOf(top.score)}.` : null,
    "A high score is evidence, not proof that the forms are related. You confirm one source, with your name and a reason, or declare that none is valid; then rules cannot be assigned to this document. With \"I trust the system\" the top-ranked source is confirmed at once under your name.",
    "The decision is saved in <code>.parent-decision.json in the document's work folder. Nothing in the document or the KB changes here and no model is called. Ranking takes about 15 seconds because the KB loads once."];
}

/** Assign step 2: how to read the review; lanes is the page's lane table (label, help, rank). */
export function reviewDetails(result, lanes) {
  const counts = result?.summary?.byLane ?? {};
  const listed = Object.keys(counts).sort((a, b) => (lanes[a]?.rank ?? 9) - (lanes[b]?.rank ?? 9))
    .map(lane => `${lanes[lane]?.label ?? lane} (${number(counts[lane])}): ${lanes[lane]?.help ?? ""}`.trim());
  const summary = result?.summary;
  return ["Each row is one item: one KB rule instance with the table, row or cell locations in this document that the model chose for its parameters. It comes from pass 1 (a placement) or from pass 2 (an extension).",
    listed.length ? "Items are sorted into review groups called lanes. The lanes in this result:" : null,
    ...listed.map(line => h("p", { class: "how-line", text: line })),
    summary ? `Applied means the item goes into the .html file for later CMS import: ${number(summary.applied)} of ${plural(summary.items, "item", "items")}, ${number(summary.appliedByPass?.PLACEMENT ?? 0)} from pass 1 and ${number(summary.appliedByPass?.EXTENSION ?? 0)} from pass 2. Items that are not applied stay here with the reason in the Applied column.` : null,
    "A pass 1 item is applied when the model assigned it and the decision can be used, at any confidence, even with a warning (lane Flagged), unless it has no KB rule, is skipped by the rule mapping or repeats an applied placement. A pass 2 item is applied only at HIGH confidence with no warning. A \"Flagged\" item is not applied when its decision cannot be used.",
    "The Model vs. Engine column compares the table, row or cell locations the model chose with the locations the program chose in Match (the engine, no model). A difference is a hint to look at that item first; it never changes what is applied. Pass 2 items are not compared and show n/a.",
    "\"Other rule types to consider\", below the table, come from pass 3. They are suggestions for your own review and are never applied or exported. Under \"Left out\" you see what the model suggested and the program did not keep, with the reason.",
    result?.markup ? "\"Controls and child rows\", below, come from pass 4: the input controls and the row hierarchy the model proposed. The applied ones go into the .html file; the others are listed there with the reason, for your own decision." : null];
}

/** Assign step 3: what the CMS file holds and what to check before importing it. */
export function downloadDetails(result) {
  const summary = result?.summary;
  return ["The .html file is the document's clean HTML with the rules script filled in with the applied items, in the form the CMS reads. Each rule is the KB source's own rule instance with the object ids of this document's cells and the form identifiers replaced. The original document is not changed, and nothing is sent to the CMS: you import the .html file yourself.",
    summary ? `It holds ${plural(summary.applied, "rule", "rules")}: ${number(summary.appliedByPass?.PLACEMENT ?? 0)} from pass 1 and ${number(summary.appliedByPass?.EXTENSION ?? 0)} from pass 2. The ${number(summary.items - summary.applied)} items that are not applied, and the suggestions, are left out.` : null,
    "A parameter whose cell cannot be tied to an object id in the clean HTML is written with the nil id 00000000-0000-0000-0000-000000000000, so an analyst can find and finish it in the CMS. The summary counts them.",
    result?.markup ? "The applied controls are written into empty cells of the clean HTML, and the applied child rows get their level class, parent row and level. A cell that already shows text or holds a control is never changed; the summary counts what was written and what was skipped." : null,
    "The form identifier comes from the package's Metadata. If none is found it is the nil id too, and the page warns you before you import.",
    "Create the file again to rewrite it for this run. Assigning the document again deletes this file with the rest of the earlier result; create it again from the new result."];
}