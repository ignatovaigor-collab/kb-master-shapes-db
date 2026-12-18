// The Studio page: shared state, the step rail, polling of a running job, and a render of every panel from that state.
import { api } from "./api.js";
import { $, badge, clear, dateTime, h, number } from "./dom.js";
import { initTitles, renderTitlePage } from "./titles.js";
import { updateBatchView, statusTrail } from "./source.js";
import { renderAlign } from "./align.js";
import { runningOf, tokensOf } from "./batchview.js";
import { renderAssign } from "./assign.js";
import { renderReview } from "./review.js";
import { renderDownload } from "./download.js";
import { forgetSummary, renderSummary } from "./summary.js";
import { initKb, showKb, leaveKb } from "./kb.js";
import { initInstructions, showInstructions, leaveInstructions } from "./instructions.js";
import { renderKbPicker } from "./kbpicker.js";
import { STAGE_TIP } from "./tips.js";
import { hasResult, runOf } from "./mode.js";

const SETUP_STEPS = [
  { n: 1, name: "Add or switch title", note: "Open or add the title package",
    tip: "Open a prepared title package, prepare one again, remove one, or add a new package from a folder on this computer.\nThe folder is copied and never changed. The Studio runs the input package processor on the copy.\nNeeds: nothing. No model is called." },
  { n: 2, name: "Align parent to target", note: "Rank and confirm each KB source",
    tip: "Give every document of the title a KB source: the existing KB document whose rules it starts from.\nThe Studio ranks the KB documents by how well their tables match; you confirm one for each document, or declare that none is valid.\nNeeds: a prepared title package and a usable KB build. No model is called." }
];
const SETUP_LOCKED = { 1: "", 2: "Locked: open a title package that is ready in step 1 first." };
const STEPS = [
  { n: 1, name: "Assign rules", note: "Match, four LLM passes, consolidate",
    tip: "One background job with six stages:\n1. Match: the program finds, for each rule of the KB source, the matching table, row and cell in the document.\n2. Judge (model, pass 1): the model decides, for each KB rule instance, whether it applies and in which cell.\n3. Extend (model, pass 2): the model checks other rows for rules the KB source has on almost every row.\n4. Suggest (model, pass 3): advice about other rule types; never applied.\n5. Markup (model, pass 4): which empty cells get an input control and which rows are child rows; controls are applied at high or medium confidence (the option on this page can limit them to high), child rows only at high; the rest left for review.\n6. Consolidate: the program combines the results and decides what is applied.\nNeeds: a confirmed KB source and a configured Azure model. Nothing is written to the document." },
  { n: 2, name: "Review result", note: "Lanes, placements, reasons",
    tip: "Read what the run decided, from the saved result file (shown with its path).\nEvery item has a lane, whether it is applied, the model's reason, and whether the program's own matching (the engine) chose the same cells.\nThe suggestions for other rule types are listed apart; they are for you only.\nNeeds: an assigned document. Nothing changes here." },
  { n: 3, name: "Download for CMS", note: "The target HTML with its rules",
    tip: "Write the file you import into the Knowledge Coach CMS: the clean target HTML with the applied rules in its rules script.\nThe original document is not changed. The page shows where the file is and what could not be placed.\nNeeds: an assigned document." }
];
const STEP_LOCKED = {
  1: "",
  2: "Locked: assign rules to the document in step 1 first; the result appears here when the job is done.",
  3: "Locked: assign rules to the document in step 1 first; the file is made from its result."
};

export const state = {
  config: null, kb: null, kbError: null, titles: [], title: null, targets: [], code: null, target: null,
  decision: null, result: null, progress: null, step: 1, job: null, jobLog: [], workspace: "assign", kbChoices: [], batch: null, batchJob: null, batchLog: [],
  // The results summary of all documents replaces the step panels while it is open.
  summary: false,
  // Every run uses the active instructions of Manage Instructions; its results are read in the "dynamic" slot.
  mode: "dynamic", instr: null, examples: new Set(), offerGated: false, markupMedium: true, setupStep: 1
};

let timer = null;
let wasBusy = false;

export const app = {
  state, api,
  notify(text, kind = "error") {
    const box = $("#message");
    clear(box, text);
    box.className = "message " + kind;
    if (kind !== "error") setTimeout(() => { if (box.textContent === text) box.className = "message hidden"; }, 6000);
  },
  async refresh() { await loadTarget(); },
  /** A step of Assign Rules; opens that tab when another one is showing. */
  go(step) {
    state.step = step;
    state.summary = false;
    if (state.workspace !== "assign") setWorkspace("assign"); else render();
  },
  /** The summary table of all documents of the title; opens the Assign Rules tab when another one is showing. */
  openSummary() {
    state.summary = true;
    forgetSummary();
    if (state.workspace !== "assign") setWorkspace("assign"); else render();
  },
  /** The review of one document, from the summary table. */
  async openResult(code) {
    state.summary = false;
    state.step = 2;
    try {
      await app.selectTarget(code);
    } catch (error) {
      state.summary = true;
      render();
      throw error;
    }
  },
  /** A step of Target Title Setup; opens that tab when another one is showing. */
  goSetup(step) {
    state.setupStep = step;
    if (state.workspace !== "setup") setWorkspace("setup"); else render();
  },
  /** Draws the Set Up panels that are showing; the others are drawn when their tab opens. */
  renderSetup() {
    if (state.workspace !== "setup") return;
    if (state.setupStep === 1) renderTitlePage(app, $("#panel-title"));
    else renderAlign(app, $("#panel-align"));
  },
  async selectTitle(id) { await loadTitle(id); },
  async selectTarget(code) { state.code = code; await loadTarget(); },
  async reloadTitles() { state.titles = await api.titles(); renderTitleCard(); },
  /** A job for the whole package started (ranking or assigning): follow it, then read the documents again. */
  async startBatch(jobId, label = "Ranking the whole package", done = "Ranking of the package", view = "job", codes = null) {
    state.batch = { jobId, label, done, view };
    state.batchProgress = null;
    state.batchTokens = {};
    if (view === "assign") {
      state.targets = await api.targets(state.title.titleId);
      state.batch.codes = codes ?? state.targets.filter(t => t.stage === "ASSIGNING").map(t => t.code);
    }
    state.batchJob = null;
    state.batchLog = [];
    app.startPolling();
    await loadTarget();
  },
  /** A title was removed: the page leaves it if it was open, for another ready title or for none. */
  async titleRemoved(id) {
    state.titles = await api.titles();
    if (state.title?.titleId !== id) { renderTitleCard(); return; }
    const next = state.titles.find(t => t.status === "READY");
    if (next) { await loadTitle(next.titleId); return; }
    state.title = null;
    state.targets = [];
    state.code = null;
    await loadTarget();
  },
  /** The KB in use may have changed: read the settings and its builds again. */
  async reloadKb() {
    state.config = await api.config();
    state.kbChoices = await api.kbPipelines().catch(() => state.kbChoices);
    try {
      state.kb = await api.kbBuilds();
      state.kbError = null;
    } catch (error) {
      state.kb = null;
      state.kbError = error.message;
    }
    render();
  },
  startPolling() {
    if (timer) return;
    timer = setInterval(tick, 1500);
    tick();
  }
};

/** Assign Rules steps the analyst may open: step 1 always (it explains a missing source), a result must exist for 2 and 3. */
export function allowedSteps() {
  const t = state.target;
  const assigned = t && hasResult(t, state.mode) && state.result;
  return { 1: true, 2: Boolean(assigned), 3: Boolean(assigned) };
}

/** Target Title Setup steps: the alignment needs a title package that is ready. */
export function allowedSetupSteps() {
  return { 1: true, 2: state.title?.status === "READY" };
}

async function setWorkspace(name, preferredId) {
  state.workspace = name;
  $("#ws-setup").classList.toggle("hidden", name !== "setup");
  $("#ws-assign").classList.toggle("hidden", name !== "assign");
  $("#ws-kb").classList.toggle("hidden", name !== "kb");
  $("#ws-instr").classList.toggle("hidden", name !== "instr");
  for (const [selector, workspace] of [["#tab-setup", "setup"], ["#tab-assign", "assign"], ["#tab-kb", "kb"], ["#tab-instr", "instr"]]) {
    $(selector).classList.toggle("active", workspace === name);
    $(selector).setAttribute("aria-current", workspace === name ? "page" : "false");
  }
  if (name !== "instr") leaveInstructions();
  if (name === "kb") await showKb(preferredId);
  else if (name === "instr") {
    leaveKb();
    await showInstructions();
  } else {
    leaveKb();
    render();
  }
}

async function init() {
  // The header wraps on narrow screens, so the sticky parts below it follow its real height.
  const header = $(".app-header");
  new ResizeObserver(() => document.documentElement.style.setProperty("--header-h", header.offsetHeight + "px")).observe(header);
  try {
    const [config, health] = await Promise.all([api.config(), api.health()]);
    state.config = config;
    if (health.status !== "ok") throw new Error("The server did not answer ok");
  } catch (error) {
    app.notify("The Studio server is not reachable: " + error.message);
    return;
  }
  state.kbChoices = await api.kbPipelines().catch(() => []);
  initKb(app);
  initInstructions(app);
  $("#tab-setup").addEventListener("click", () => setWorkspace("setup"));
  $("#tab-assign").addEventListener("click", () => setWorkspace("assign"));
  $("#tab-kb").addEventListener("click", () => setWorkspace("kb"));
  $("#tab-instr").addEventListener("click", () => setWorkspace("instr"));
  try {
    state.kb = await api.kbBuilds();
  } catch (error) {
    state.kbError = error.message;
  }
  initTitles(app);
  $("#title-open").addEventListener("click", () => app.goSetup(1));
  $("#summary-open").addEventListener("click", () => app.openSummary());
  state.titles = await api.titles();
  const view = parseHash();
  const start = state.titles.find(t => t.titleId === view.titleId) || state.titles.find(t => t.status === "READY") || state.titles[0];
  if (start) {
    await loadTitle(start.titleId, start.titleId === view.titleId ? view.code : null);
    if (view.workspace === "assign" && allowedSteps()[view.step]) state.step = view.step;
    if (view.workspace === "setup" && allowedSetupSteps()[view.step]) state.setupStep = view.step;
  }
  render();
  await setWorkspace(view.workspace, view.workspace === "kb" ? view.code : undefined);
}

/** The page address names the tab and where the analyst was; an old address #title/code/step still opens (step 1 was the alignment). */
function parseHash() {
  const parts = location.hash.replace(/^#/, "").split("/");
  const [first] = parts;
  if (!first || first === "kb") return { workspace: "kb", code: parts[1] };
  if (first === "instructions") return { workspace: "instr" };
  if (first === "setup") return { workspace: "setup", titleId: parts[1], step: Number(parts[2]) };
  if (first === "assign") return { workspace: "assign", titleId: parts[1], code: parts[2], step: Number(parts[3]) };
  const old = Number(parts[2]);
  return old >= 2 ? { workspace: "assign", titleId: first, code: parts[1], step: old - 1 } : { workspace: "setup", titleId: first, code: parts[1], step: 2 };
}

async function loadTitle(id, preferredCode) {
  state.title = await api.title(id);
  state.targets = state.title.status === "READY" ? await api.targets(id) : [];
  state.titles = await api.titles();
  const code = state.targets.some(t => t.code === preferredCode) ? preferredCode
    : state.targets.some(t => t.code === state.code) ? state.code : state.targets[0]?.code ?? null;
  state.code = code;
  state.step = 1;
  state.summary = false;
  await loadTarget();
  await reattachBatch();
  if (state.title.status === "PREPARING") app.startPolling();
}

/** A package job started before a reload, or in another tab, is followed again; its documents are the ones with a confirmed source. */
async function reattachBatch() {
  if (state.batch || !state.targets.some(t => t.stage === "ASSIGNING")) return;
  const job = (await api.jobs().catch(() => [])).find(j => j.kind === "assign-all" && (j.status === "RUNNING" || j.status === "QUEUED"));
  if (!job) return;
  await app.startBatch(job.jobId, "Assigning rules to the whole package", "Assigning the package", "assign",
    state.targets.filter(t => t.parentMode === "CONFIRMED").map(t => t.code));
}

async function loadTarget() {
  if (!state.title || !state.code) {
    state.target = state.decision = state.result = state.progress = null;
    render();
    return;
  }
  const t = await api.target(state.title.titleId, state.code);
  state.target = t;
  state.decision = null;
  state.result = null;
  state.progress = null;
  if (t.stage !== "NEW") state.decision = await api.parent(state.title.titleId, state.code).catch(() => null);
  if (hasResult(t)) {
    state.result = await api.result(state.title.titleId, state.code).catch(() => null);
    state.progress = await api.progress(state.title.titleId, state.code).catch(() => null);
  }
  state.instr = await readInstructions();
  state.targets = state.targets.map(x => x.code === t.code ? { ...x, ...t } : x);
  if (!allowedSteps()[state.step]) state.step = 1;
  if (t.busy) app.startPolling();
  wasBusy = Boolean(t.busy);
  render();
}

/** Whether a run can start (prompts imported and at least one active card), how many rules lack a card, and the cards that have examples. */
async function readInstructions() {
  try {
    const status = await api.instructions();
    const cards = status.imported ? (await api.instructionItems("cards")).filter(c => c.hasExamples) : [];
    return { imported: status.imported, missingCards: status.missingCards ?? 0, cards };
  } catch {
    return null;
  }
}

async function tick() {
  try {
    if (state.batch) await followBatch();
    if (state.title?.status === "PREPARING") {
      const title = await api.title(state.title.titleId);
      if (title.status !== "PREPARING") {
        await loadTitle(title.titleId);
        app.notify(title.status === "READY" ? `Title ${title.name} is ready: ${title.documents} documents` : "Preparing the title failed: " + title.message,
          title.status === "READY" ? "success" : "error");
      }
      state.title = title;
      renderTitleCard();
      app.renderSetup();
    }
    const t = state.target;
    if (t && (t.busy || wasBusy)) {
      const fresh = await api.target(state.title.titleId, state.code);
      if (fresh.jobId) {
        state.job = await api.job(fresh.jobId);
        state.jobLog = await api.jobLog(fresh.jobId, 0);
        state.progress = await api.progress(state.title.titleId, state.code, state.mode).catch(() => state.progress);
      }
      if (!fresh.busy) {
        const runFailed = t.stage === "ASSIGNING" && fresh.dynamic?.state === "FAILED";
        const failed = fresh.stage === "FAILED" || runFailed;
        await loadTarget();
        app.notify(failed ? "The action failed: " + (runFailed ? fresh.dynamic.message : fresh.message) : "Done", failed ? "error" : "success");
        stopIfIdle();
        return;
      }
      state.target = fresh;
      wasBusy = true;
      app.renderSetup();
      renderAssign(app, $("#panel-assign"));
    } else {
      stopIfIdle();
    }
  } catch (error) {
    app.notify(error.message);
    stopIfIdle(true);
  }
}

/** Shows the batch job's progress; when it ends, the documents (their stages) are read again. */
async function followBatch() {
  const { jobId } = state.batch;
  state.batchJob = await api.job(jobId);
  state.batchLog = await api.jobLog(jobId, 0);
  if (state.batchJob.status === "QUEUED" || state.batchJob.status === "RUNNING") {
    if (state.batch.view === "assign") await readAssignBatch();
    updateBatchView(app);
    return;
  }
  const job = state.batchJob;
  const done = state.batch.done;
  state.batch = null;
  state.targets = await api.targets(state.title.titleId);
  await loadTarget();
  app.notify(job.status === "DONE" ? `${done} finished` : `${done} ${job.status.toLowerCase()}: ${job.message ?? "see the job log"}`,
    job.status === "DONE" ? "success" : "error");
}

/** Reads the documents and the running one's model progress, and keeps both document lists current without rebuilding them. */
async function readAssignBatch() {
  const id = state.title.titleId;
  state.targets = await api.targets(id);
  const running = runningOf(state.targets, state.batch.codes);
  state.batchProgress = running ? await api.progress(id, running.code, state.mode).catch(() => null) : null;
  if (running) state.batchTokens[running.code] = tokensOf(state.batchProgress);
  state.batch.read ??= new Set();
  for (const t of state.targets) {
    if (!state.batch.codes.includes(t.code) || state.batch.read.has(t.code) || (t.stage !== "ASSIGNED" && t.stage !== "FAILED")) continue;
    state.batch.read.add(t.code);
    state.batchTokens[t.code] = tokensOf(await api.progress(id, t.code, state.mode).catch(() => null));
  }
  const label = t => `${t.code} · ${statusTrail(t).join(" → ")}`;
  for (const option of document.querySelectorAll(".doc-switch select option")) {
    const t = state.targets.find(x => x.code === option.value);
    if (t && option.textContent !== label(t)) option.textContent = label(t);
  }
  if (assignedOnly && listedAssigned !== assignedCodes()) renderContextBar();
  app.renderSetup();
}

const assignedCodes = () => state.targets.filter(t => t.stage === "ASSIGNED").map(t => t.code).join();

function stopIfIdle(force = false) {
  if (!timer) return;
  if (force || (!state.target?.busy && !state.batch && state.title?.status !== "PREPARING")) {
    clearInterval(timer);
    timer = null;
    wasBusy = false;
  }
}

function renderHeader() {
  const status = $("#header-status");
  const kb = state.kb?.builds?.find(b => b.usable);
  clear(status,
    badge(state.config ? "Server ok" : "Server?", state.config ? "green" : "red", state.config ? "The Studio server answered its health check." : "The Studio server did not answer."),
    state.kbError ? badge("KB: " + state.kbError, "red", "The KB database could not be read. Pick another KB or fix the file.")
      : kb ? badge(`KB ${kb.buildId} · ${kb.status}${kb.shadowOnly ? " (shadow runs only)" : ""}`, kb.shadowOnly ? "amber" : "green",
        kb.shadowOnly ? "The KB build rule assignment reads. It is not published yet, so runs are shadow runs only." : "The published KB build that rule assignment reads.")
        : badge("No usable KB build", "red", "The KB database has no build that can be used. Build and publish one in the Manage Knowledge Base tab."),
    badge(state.config?.azure?.configured ? "Azure OpenAI configured" : "Azure OpenAI not configured", state.config?.azure?.configured ? "green" : "amber",
      azureTip(state.config?.azure)),
    explainMenu());
}

const EXPLAIN_DOCS = [
  { name: "bigpicture", label: "Big Picture", tip: "The concept on one page (PDF), in a new window." },
  { name: "readme", label: "README", tip: "The system README (PDF), in a new window." }
];
let explain = null;

/** The "Explain" dropdown; built once and moved back in on every header redraw, so a polling refresh never closes it. */
function explainMenu() {
  if (explain) return explain;
  const list = h("div", { class: "header-menu-list" }, EXPLAIN_DOCS.map(d =>
    h("a", { href: `/docs/${d.name}.pdf`, target: "_blank", rel: "noopener", title: d.tip, text: d.label,
      onclick: () => { explain.open = false; } })));
  explain = h("details", { class: "header-menu" },
    h("summary", { class: "badge badge-neutral", title: "Open a document that explains the system" }, "Explain"), list);
  // The chip sits at the right edge on a wide header and at the left when the header wraps; open towards the side that fits.
  explain.addEventListener("toggle", () => {
    if (!explain.open) return;
    list.classList.remove("start");
    if (list.getBoundingClientRect().left < 0) list.classList.add("start");
  });
  document.addEventListener("click", event => { if (!explain.contains(event.target)) explain.open = false; });
  document.addEventListener("keydown", event => { if (event.key === "Escape") explain.open = false; });
  return explain;
}

/** The model settings every request uses and what a request holds; the key and the endpoint are never sent to the page. */
function azureTip(a) {
  if (!a) return "The Studio has not read the Azure settings yet.";
  const missing = [!a.fileFound ? "the config file" : null, !a.keyPresent ? "the API key" : null, !a.endpointHttps ? "an https endpoint" : null].filter(Boolean);
  const settings = `Model: ${a.model}\nReasoning effort: ${a.reasoningEffort}\nMax completion tokens: ${number(a.maxCompletionTokens)} (reasoning and answer together)\n`
    + `Timeout: ${a.timeoutSeconds} s per request\nParallel requests: ${a.workers}`;
  const request = "Each request holds a system prompt and the document's packet, and asks for a JSON answer that must match a strict schema. No temperature is set.\n"
    + "Pass 1 (judge), pass 2 (extend) and pass 3 (suggest) use these same settings.";
  return (a.configured ? "The endpoint and key were found (they are never shown)." : `Not ready: missing ${missing.join(", ") || "settings"}. Set endpoint and apiKey in the config file.`)
    + `\n\n${settings}\n\n${request}\n\nChange them in: ${a.configFile}`;
}

function renderKbDetails() {
  const list = $("#kb-details");
  if (state.kbError) { clear(list, h("div", {}, h("dt", { text: "Error" }), h("dd", { text: state.kbError }))); return; }
  clear(list, (state.kb?.builds ?? []).map(b => h("div", {},
    h("dt", { text: b.status }), h("dd", {}, b.buildId, b.active ? " · active" : "", b.shadowOnly ? " · shadow runs only" : ""))),
    state.kb ? h("div", {}, h("dt", { text: "Schema" }), h("dd", { text: String(state.kb.schemaVersion) })) : null,
    state.config ? h("div", {}, h("dt", { text: "Source" }), h("dd", { text: state.config.kbSource === "pipeline" ? `Build ${state.config.kbPipelineId} made here` : "Start-up KB" })) : null);
}

function renderStepList(list, steps, current, allowed, go, locked) {
  clear(list, steps.map(s => {
    const complete = s.n < current && allowed[s.n];
    const button = h("button", {
      type: "button", class: "step-button", disabled: !allowed[s.n], onclick: () => go(s.n),
      title: allowed[s.n] ? `Step ${s.n}: ${s.name}\n${s.tip}` : locked[s.n]
    }, h("span", { text: String(s.n) }), h("div", {}, h("strong", { text: s.name }), h("small", { text: s.note })));
    return h("li", { class: [s.n === current ? "active" : "", complete ? "complete" : "", allowed[s.n] && s.n !== current ? "available" : ""].join(" ").trim() }, button);
  }));
}

function renderSteps() {
  renderStepList($("#step-list"), STEPS, state.summary ? 0 : state.step, allowedSteps(), app.go, STEP_LOCKED);
  renderStepList($("#setup-step-list"), SETUP_STEPS, state.setupStep, allowedSetupSteps(), app.goSetup, SETUP_LOCKED);
}

function renderTitleCard() {
  const t = state.title;
  clear($("#title-card-body"),
    h("strong", { text: t ? t.name : "No title yet" }),
    h("small", { text: t ? `${t.status === "READY" ? number(t.documents) + " documents" : t.status.toLowerCase()} · prepared ${dateTime(t.preparedAt) || "—"}` : "Add a title package to begin" }));
}

function renderContextBar() {
  const t = state.target;
  const bar = $("#context");
  bar.className = "context-bar" + (t && !state.summary ? "" : " hidden");
  if (!t) return;
  clear(bar,
    documentSwitch(t),
    h("div", { class: "context-arrow", "aria-hidden": "true", text: "→" }),
    cell("KB source", t.parentForm ? `${t.parentForm}${t.parentMode === "CONFIRMED" ? "" : " (recommended)"}` : "Not chosen",
      "The KB document whose rules this document starts from. 'Recommended' means nobody has confirmed it yet."),
    cell("Stage", t.stage.replaceAll("_", " ").toLowerCase(), STAGE_TIP[t.stage]),
    cell("Run", runOf(t) || "—", "The id of the latest rule assignment run for this document."));
}

const cell = (label, value, tip) => h("div", { title: tip }, h("span", { text: label }), h("strong", { text: value }));

let assignedOnly = false;
let listedAssigned = "";

/** Switches to another document of the title from any step; the step stays when that document has it. */
function documentSwitch(t) {
  listedAssigned = assignedCodes();
  const docs = state.targets.filter(x => !assignedOnly || x.stage === "ASSIGNED" || x.code === t.code);
  const go = code => app.selectTarget(code).catch(e => app.notify(e.message));
  const select = h("select", { "aria-label": "Document", title: "Switch to another document of this title. You stay on this step when that document has it.",
    onchange: event => go(event.target.value) },
  docs.map(x => h("option", { value: x.code, selected: x.code === t.code }, `${x.code} · ${statusTrail(x).join(" → ")}`)));
  const only = h("input", { type: "checkbox", checked: assignedOnly });
  only.addEventListener("change", () => { assignedOnly = only.checked; renderContextBar(); });
  return h("div", { class: "doc-cell" }, h("span", { text: "Document" }),
    h("div", { class: "doc-switch" }, select),
    h("label", { class: "assigned-only", title: "List only the documents that already have assigned rules" }, only, "Assigned only"));
}

function renderExportCard() {
  const ready = allowedSteps()[3];
  $("#export-card").className = "export-card" + (ready ? " ready" : "");
  $("#export-info").textContent = ready ? `${state.result.summary.applied} rules can be exported for ${state.code}.` : "Assign rules to a document to enable the download.";
  $("#export-button").disabled = !ready;
}

export function render() {
  renderHeader();
  renderKbPicker(app, $("#kb-picker"));
  renderKbDetails();
  renderSteps();
  renderTitleCard();
  renderContextBar();
  renderExportCard();
  for (const n of [1, 2, 3]) {
    for (const panel of document.querySelectorAll(`[data-step="${n}"].panel`)) panel.classList.toggle("hidden", state.summary || n !== state.step);
  }
  $("#panel-summary").classList.toggle("hidden", !state.summary);
  $("#summary-open").disabled = state.title?.status !== "READY";
  $("#summary-open").setAttribute("aria-pressed", String(state.summary));
  for (const n of [1, 2]) {
    for (const panel of document.querySelectorAll(`[data-setup-step="${n}"].panel`)) panel.classList.toggle("hidden", n !== state.setupStep);
  }
  app.renderSetup();
  renderAssign(app, $("#panel-assign"));
  renderReview(app, $("#panel-review"));
  renderDownload(app, $("#panel-download"));
  if (state.summary) renderSummary(app, $("#panel-summary"));
  if (state.title && state.workspace === "assign" && state.code) history.replaceState(null, "", `#assign/${state.title.titleId}/${state.code}/${state.step}`);
  if (state.title && state.workspace === "setup") history.replaceState(null, "", `#setup/${state.title.titleId}/${state.setupStep}`);
}

$("#export-button").addEventListener("click", () => app.go(3));
init().catch(error => app.notify(error.message));
