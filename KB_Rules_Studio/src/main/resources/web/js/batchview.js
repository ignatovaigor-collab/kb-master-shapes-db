// A job over the whole package: the counts, one bar, what runs now, a row per document, the token total and the log.
import { badge, h, number } from "./dom.js";
import { stageOf } from "./assignprogress.js";
import { cancel, jobView } from "./jobview.js";
import { logBox } from "./logbox.js";
import { STAGES } from "./passinfo.js";

const TAIL = 30;
// The box is redrawn on every poll, so whether the log is open is kept here.
let logOpen = false;

/** The running document of an assigning batch: the one past "waiting for its turn". */
export const runningOf = (targets, codes) =>
  targets.find(t => codes?.includes(t.code) && t.stage === "ASSIGNING" && !/^waiting/i.test(t.message ?? ""));

/** Tokens a document's model passes have used, from its progress. */
export const tokensOf = progress => Object.values(progress?.passes ?? {}).reduce(
  (sum, p) => ({ in: sum.in + (p.promptTokens ?? 0), out: sum.out + (p.completionTokens ?? 0) }), { in: 0, out: 0 });

/** kind "pointer" is the one line on the Set Up page; anything else is the full box of the Assign step. */
export function batchBody(app, kind) {
  if (app.state.batch.view !== "assign") return jobView(app, app.state.batch.label, app.state.batchJob, app.state.batchLog);
  return kind === "pointer" ? pointer(app) : assignBatch(app);
}

/** A Dynamic run gives the stage back when it ends, so a finished document is read from its Dynamic record. */
const seen = (t, mode) => (mode === "dynamic" && t.stage !== "ASSIGNING" && t.dynamic ? { ...t, stage: t.dynamic.state, message: t.dynamic.message } : t);

function figures(app) {
  const { batch, targets, mode } = app.state;
  const rows = targets.filter(t => batch.codes?.includes(t.code)).map(t => seen(t, mode));
  const count = stage => rows.filter(t => t.stage === stage).length;
  const running = runningOf(targets, batch.codes);
  const assigned = count("ASSIGNED");
  const failed = count("FAILED");
  const waiting = rows.filter(t => t.stage === "ASSIGNING").length - (running ? 1 : 0);
  const finished = assigned + failed;
  const total = rows.length || app.state.batchJob?.progressTotal || 0;
  const line = `Document ${number(Math.min(finished + 1, total))} of ${number(total)} · ${number(assigned)} assigned · ${number(failed)} failed · ${number(waiting)} waiting`;
  return { rows, running, finished, total, line };
}

function pointer(app) {
  return h("div", { class: "job-view" },
    h("p", {}, h("strong", { text: app.state.batch.label })),
    h("p", { class: "subtle", text: figures(app).line }),
    h("button", { type: "button", class: "button secondary", title: "Open Assign Rules, where the progress of the whole package is shown", onclick: () => app.go(1) }, "Open the progress in Assign Rules"));
}

function assignBatch(app) {
  const { batch, batchJob: job, batchLog, batchProgress, batchTokens } = app.state;
  const { rows, running, finished, total, line } = figures(app);
  const inside = running ? Math.max(stageOf(running.message), 0) / STAGES.length : 0;
  const fill = h("i");
  fill.style.width = total ? Math.round(100 * Math.min(1, (finished + inside) / total)) + "%" : "";
  const used = Object.values(batchTokens ?? {}).reduce((sum, t) => ({ in: sum.in + t.in, out: sum.out + t.out }), { in: 0, out: 0 });
  const log = h("details", { class: "tech-log", open: logOpen }, h("summary", { text: "Technical log" }),
    logBox("batch", batchLog.slice(-TAIL).map(l => l.line).join("\n") || "Waiting for output…"));
  log.addEventListener("toggle", () => { logOpen = log.open; });
  return h("div", { class: "job-view" },
    h("p", {}, h("strong", { text: batch.label }), " ", badge(job ? job.status.toLowerCase() : "starting", "blue")),
    h("p", { class: "subtle", text: line }),
    h("div", { class: "progress", role: "progressbar" }, fill),
    running ? h("p", { class: "batch-now", text: nowLine(running, batchProgress) }) : null,
    h("p", { class: "subtle", title: "What the model calls have used so far in this run; it is billed per token", text: `Tokens so far: ${number(used.in)} in · ${number(used.out)} out` }),
    h("ul", { class: "batch-docs", "aria-label": "Documents of this package run" }, rows.map(t => docRow(app, t))),
    log,
    job ? h("button", { type: "button", class: "button quiet", title: "Ask the job to stop at its next check. Documents already assigned are kept; the rest go back to their confirmed source.", onclick: () => cancel(app, job.jobId) }, "Cancel") : null);
}

function nowLine(running, progress) {
  const stage = STAGES[stageOf(running.message)];
  const pass = stage?.pass ? progress?.passes?.[stage.pass] : null;
  const parts = [`Now: ${running.code}`, stage ? stage.name : running.message];
  if (pass?.chunksTotal) parts.push(`${pass.chunksDone} of ${pass.chunksTotal} packets answered`);
  return parts.join(" · ");
}

function docRow(app, t) {
  const text = { ASSIGNED: `assigned · ${t.message ?? ""}`, FAILED: `failed · ${t.message ?? ""}`, PARENT_CONFIRMED: t.message ?? "not assigned" }[t.stage]
    ?? (/^waiting/i.test(t.message ?? "") ? "waiting" : `running · ${t.message ?? ""}`);
  return h("li", { class: "batch-doc batch-" + t.stage.toLowerCase() },
    h("button", { type: "button", title: `Open ${t.code}`, onclick: () => app.selectTarget(t.code).catch(e => app.notify(e.message)) }, t.code),
    h("span", { text }));
}
