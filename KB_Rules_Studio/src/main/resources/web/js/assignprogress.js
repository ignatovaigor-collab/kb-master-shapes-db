// The stages of "Assign rules" with what each does and why, and how far the model passes have come.
import { badge, h, number } from "./dom.js";
import { extensionSkipText, GLOSSARY, how, leftOutLine, plural, stageDetails } from "./explain.js";
import { cancel } from "./jobview.js";
import { debugBox } from "./llmdebug.js";
import { logBox } from "./logbox.js";
import { STAGES } from "./passinfo.js";

const TAIL = 30;
// The log is redrawn on every poll, so whether it is open is kept here.
let logOpen = false;

/** mode: "preview" before a run, "live" while the job runs, "summary" after it finished; view {progress, current} draws another document's run. */
export function assignProgress(app, mode, view) {
  const progress = view ? view.progress : app.state.progress;
  const current = view ? view.current : mode === "live" ? liveStage(app) : mode === "summary" ? STAGES.length : -1;
  const passes = progress?.passes ?? {};
  const ctx = { app, passes, result: app.state.result, screening: progress?.extensionScreening, match: progress?.match };
  const title = { preview: "What will happen", live: "What is happening", summary: "What was done" }[mode];
  return h("section", { class: "stage-box", "aria-live": mode === "live" ? "polite" : null },
    h("h3", { text: title }),
    how("glossary", "Words used on this page", GLOSSARY),
    h("ol", { class: "stage-list" }, STAGES.map((stage, i) => stageRow(stage, i, current, passes[stage.pass], Boolean(progress), mode, ctx))),
    h("p", { class: "subtle", text: "The model never writes to the document. Passes 1 to 4 call the model; the program does the rest." }));
}

function stageRow(stage, i, current, pass, known, mode, ctx) {
  const state = i < current ? (known && stage.pass && !pass ? "skipped" : "done") : i === current ? "running" : "waiting";
  const marker = { done: "✓", skipped: "–", running: "●", waiting: "○" }[state];
  return h("li", { class: `stage stage-${state}` },
    h("span", { class: "stage-mark", text: marker, "aria-hidden": "true" }),
    h("div", { class: "stage-body" },
      h("p", {}, h("strong", { text: stage.name }), " ", badge(stage.model ? "uses the model" : "program only", stage.model ? "blue" : "neutral",
        stage.model ? "This stage sends requests to Azure OpenAI" : "This stage runs on this computer; no model call"),
      state === "running" && mode === "live" ? h("span", { class: "subtle", text: " · running now" }) : null),
      h("p", { class: "subtle", text: stage.what }),
      h("p", { class: "subtle", text: "Why: " + stage.why }),
      state === "done" ? resultLine(stage, ctx) : null,
      state === "skipped" ? h("p", { class: "stage-note", text: stage.key === "extend" ? extensionSkipText(ctx.screening) : stage.skipped }) : null,
      pass && state !== "waiting" ? passDetail(stage, pass, state) : null,
      how("stage-" + stage.key, "How this works", stageDetails(stage.key, ctx)),
      pass && state !== "waiting" && stage.model ? debugBox(ctx.app, stage) : null));
}

/** The stage being run: this document's own job counts steps; the package job counts documents, so the stage is read from the document. */
function liveStage(app) {
  const { job, target } = app.state;
  if (job?.kind !== "assign-all") return job?.progressDone ?? 0;
  return stageOf(target?.message);
}

/** Index of the stage a document's message names, -1 when it names none (for example while it waits). */
export function stageOf(message) {
  const text = (message ?? "").toLowerCase();
  return STAGES.findIndex(stage => text.startsWith(stage.key));
}

/** What the stage produced, in one line; the model passes show theirs in passDetail. */
function resultLine(stage, ctx) {
  const summary = ctx.result?.summary;
  let text = null;
  if (stage.key === "match" && ctx.match?.proposals) {
    text = `${plural(ctx.match.proposals, "KB rule instance", "KB rule instances")} carried over from the KB source.`;
  } else if (stage.key === "suggest" && summary && summary.suggestions !== undefined) {
    text = `${plural(summary.suggestions, "suggestion", "suggestions")} came back (advisory only).`;
    const left = leftOutLine(summary.suggestionsLeftOut);
    if (left) text += " " + left;
  } else if (stage.key === "markup" && summary && summary.markupControlsApplied !== undefined) {
    text = `${plural(summary.markupControlsApplied, "control", "controls")} and ${plural(summary.markupRowsApplied, "child row", "child rows")} applied; `
      + `${number(summary.markupControlsForReview + summary.markupRowsForReview)} left for review.`;
  } else if (stage.key === "consolidate" && summary) {
    const by = summary.appliedByPass ?? {};
    const differ = summary.byAgreement?.DISAGREE;
    text = `${number(summary.applied)} of ${plural(summary.items, "item", "items")} applied (${number(by.PLACEMENT ?? 0)} from pass 1, ${number(by.EXTENSION ?? 0)} from pass 2)`
      + (differ ? `; ${number(differ)} differ from the engine.` : ".");
  }
  return text ? h("p", { class: "stage-result", text }) : null;
}

function passDetail(stage, pass, state) {
  const total = pass.chunksTotal;
  const fill = h("i");
  fill.style.width = total ? Math.round(100 * Math.min(1, pass.chunksDone / total)) + "%" : "";
  const parts = [`${pass.chunksDone} of ${total} packets answered`, `${number(pass.items)} ${stage.unit[pass.items === 1 ? 0 : 1]}`,
    `${number(pass.promptTokens)} tokens in, ${number(pass.completionTokens)} out`];
  const seconds = elapsed(pass);
  if (seconds !== null) parts.push(`${seconds} s`);
  if (pass.chunksFailed > 0 && state === "running") parts.push(`${pass.chunksFailed} to retry`);
  return h("div", { class: "stage-pass" },
    state === "running" && total ? h("div", { class: "progress", role: "progressbar" }, fill) : null,
    h("small", { text: parts.join(" · "), title: `${stage.unitTip}\nThey are sent in packets; each packet is one model call. Tokens are what the calls have used so far.` }));
}

/** Seconds a finished pass took; both stamps are written the same way, so their difference is right. */
function elapsed(pass) {
  if (!pass.startedAt || !pass.finishedAt) return null;
  const parse = s => Date.parse(s.replace("Z", "").slice(0, 23));
  const seconds = Math.round((parse(pass.finishedAt) - parse(pass.startedAt)) / 1000);
  return Number.isFinite(seconds) && seconds >= 0 ? seconds : null;
}

/** The running job: overall step, the stage list, the log tucked away, and a way to stop. */
export function liveAssign(app, title) {
  const { job, jobLog } = app.state;
  const total = job?.progressTotal ?? 0;
  const batch = job?.kind === "assign-all";
  const where = batch ? ` document ${Math.min(job.progressDone + 1, total)} of ${total}` : ` step ${Math.min((job?.progressDone ?? 0) + 1, total)} of ${total}`;
  const log = h("details", { class: "tech-log", open: logOpen }, h("summary", { text: "Technical log" }),
    logBox("assign", jobLog.slice(-TAIL).map(l => l.line).join("\n") || "Waiting for output…"));
  log.addEventListener("toggle", () => { logOpen = log.open; });
  return h("div", { class: "job-view" },
    h("p", {}, h("strong", { text: title }), " ", badge(job ? job.status.toLowerCase() : "starting", "blue"),
      total ? h("span", { class: "subtle", text: where }) : null),
    batch && /^waiting/i.test(app.state.target?.message ?? "")
      ? h("p", { class: "stage-note", text: "This document waits for its turn: the package's documents are assigned one after another." }) : null,
    assignProgress(app, "live"),
    log,
    job ? h("button", { type: "button", class: "button quiet", title: "Ask the job to stop at its next check. Work already done is kept.", onclick: () => cancel(app, job.jobId) }, "Cancel") : null);
}
