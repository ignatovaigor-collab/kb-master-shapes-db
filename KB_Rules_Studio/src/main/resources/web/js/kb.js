// The Manage Knowledge Base workspace: input packages, new KB builds, approval, publication and the KB the Assign Rules workspace uses.
import { $, badge, clear, dateTime, h, number } from "./dom.js";
import { jobView } from "./jobview.js";
import { renderKbPicker } from "./kbpicker.js";
import { BUILD_STATE_TIP } from "./tips.js";

const STEPS = [
  { key: "PROCESS", name: "Process the input packages", report: "completeness" },
  { key: "SHAPES", name: "Build the reference database" },
  { key: "REBUILD", name: "Build it again (second database)" },
  { key: "VERIFY", name: "Compare the two databases", report: "rebuild" },
  { key: "VALIDATE", name: "Validate the build", report: "publication" },
  { key: "CHECK", name: "Check that it can be published" },
  { key: "PUBLISH", name: "Publish" }
];
const STATE_TONE = { RUNNING: "blue", FAILED: "red", NEW: "neutral", VALIDATED: "amber", READY: "amber", PUBLISHED: "green" };
const STATE_TEXT = { RUNNING: "running", FAILED: "failed", NEW: "new", VALIDATED: "needs approval", READY: "ready to publish", PUBLISHED: "published" };
const MARK = { DONE: "✓", FAILED: "✗", RUNNING: "…" };

const kb = { packages: null, pipelines: [], id: null, detail: null, job: null, jobLog: [], report: null, error: null };
const draft = { name: "", path: "", label: "", reviewer: "", reviewOnly: "", conflict: "", confirm: "" };
let app = null;
let timer = null;

export function initKb(application) {
  app = application;
  document.addEventListener("kb-changed", () => { if (app.state.workspace === "kb") showKb(); });
}

export async function showKb(preferredId) {
  try {
    await loadAll();
    const wanted = preferredId || kb.id;
    kb.id = kb.pipelines.some(p => p.pipelineId === wanted) ? wanted : kb.pipelines[0]?.pipelineId ?? null;
    await loadDetail();
    kb.error = null;
  } catch (error) {
    kb.error = error.message;
  }
  render();
}

export function leaveKb() {
  stopPolling();
}

async function loadAll() {
  const [packages, pipelines] = await Promise.all([app.api.kbPackages(), app.api.kbPipelines()]);
  kb.packages = packages;
  kb.pipelines = pipelines;
}

async function loadDetail() {
  let detail = null;
  let job = null;
  let log = [];
  if (kb.id) {
    try {
      detail = await app.api.kbPipeline(kb.id);
    } catch (error) {
      kb.id = null;
    }
  }
  if (detail?.busy && detail.jobId) {
    job = await app.api.job(detail.jobId);
    log = await app.api.jobLog(detail.jobId, 0);
  }
  kb.detail = detail;
  kb.job = job;
  kb.jobLog = log;
  if (detail?.busy) startPolling();
}

function startPolling() {
  if (!timer && app.state.workspace === "kb") timer = setInterval(tick, 2000);
}

function stopPolling() {
  if (timer) clearInterval(timer);
  timer = null;
}

async function tick() {
  try {
    const was = kb.detail;
    await loadDetail();
    kb.pipelines = await app.api.kbPipelines();
    if (!kb.detail?.busy) {
      stopPolling();
      await loadAll();
      await app.reloadKb();
      const failed = kb.detail?.state === "FAILED";
      if (was?.busy) app.notify(failed ? `The step ${kb.detail.failedStep} failed: ${kb.detail.steps[kb.detail.failedStep]?.message ?? ""}` : "The job finished", failed ? "error" : "success");
    }
    render();
  } catch (error) {
    stopPolling();
    app.notify(error.message);
  }
}

/** Runs one action, shows its error if it fails, and reloads the workspace. */
async function act(action, done) {
  try {
    const result = await action();
    await loadAll();
    if (result?.pipelineId) kb.id = result.pipelineId;
    await loadDetail();
    if (done) app.notify(done, "success");
  } catch (error) {
    app.notify(error.message);
    try {
      await loadAll();
      await loadDetail();
    } catch (ignored) {
      // The first error is the one worth showing.
    }
  }
  render();
}

export function render() {
  renderSidebar();
  renderPackages();
  renderBuild();
  if (app.state.workspace === "kb") history.replaceState(null, "", kb.id ? `#kb/${kb.id}` : "#kb");
}

const mb = bytes => (bytes / (1024 * 1024)).toFixed(1) + " MB";
const anyBusy = () => kb.pipelines.some(p => p.busy);

// ---------------------------------------------------------------- sidebar

function renderSidebar() {
  app.state.kbChoices = kb.pipelines;
  renderKbPicker(app, $("#kb-use-body"));
  clear($("#kb-build-list"), kb.pipelines.length
    ? kb.pipelines.map(p => h("li", {},
      h("button", { type: "button", class: "build-item" + (p.pipelineId === kb.id ? " active" : ""), title: "Show this build's steps and actions", onclick: () => select(p.pipelineId) },
        h("strong", { text: p.label }),
        h("small", { text: p.pipelineId + (p.selected ? " · in use" : "") }),
        badge(STATE_TEXT[p.state] ?? p.state, STATE_TONE[p.state] ?? "neutral", BUILD_STATE_TIP[p.state]))))
    : h("li", { class: "subtle", text: "None yet" }));
}

async function select(id) {
  kb.id = id;
  kb.report = null;
  draft.reviewOnly = draft.conflict = draft.confirm = "";
  stopPolling();
  try {
    await loadDetail();
  } catch (error) {
    app.notify(error.message);
  }
  render();
}

async function switchKb(body, done) {
  await act(async () => {
    await app.api.selectKb(body);
    await app.reloadKb();
  }, done);
}

// ---------------------------------------------------------------- packages

function renderPackages() {
  const el = $("#kb-packages");
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "INPUT" }), h("h2", { text: "Input packages" })));
  if (!kb.packages) {
    clear(el, heading, h("div", { class: "empty-state", text: kb.error ? "The Manage Knowledge Base workspace could not load: " + kb.error : "Loading…" }));
    return;
  }
  const locked = anyBusy();
  const rows = kb.packages.packages.map(p => h("tr", {},
    h("td", { text: p.name }), h("td", { text: number(p.files) }), h("td", { text: mb(p.bytes) }),
    h("td", {}, h("button", { type: "button", class: "button quiet", disabled: locked, title: locked ? "A build is running" : "Remove this package from the list and delete the Studio's copy. The folder you named is not touched.", onclick: () => act(() => app.api.removeKbPackage(p.name), `Removed ${p.name}`) }, "Remove"))));
  const shipped = kb.packages.sources.filter(s => !s.added);
  const name = h("input", { type: "text", maxlength: 80, placeholder: "CommercialTitle_Audit" });
  const path = h("input", { type: "text", placeholder: "C:\\Packages\\CommercialTitle_Audit_input" });
  name.value = draft.name;
  path.value = draft.path;
  name.addEventListener("input", () => { draft.name = name.value; });
  path.addEventListener("input", () => { draft.path = path.value; });
  const add = h("button", { type: "button", class: "button secondary", disabled: locked, title: locked ? "A build is running" : "Copy the folder into the Studio's work folder and add it to the list. The folder itself is not changed." }, "Add package");
  add.addEventListener("click", () => act(async () => {
    await app.api.addKbPackage(draft.name, draft.path);
    draft.name = draft.path = "";
  }, "Package added"));
  const label = h("input", { type: "text", maxlength: 80, placeholder: "Optional label, for example 2026 December corpus" });
  label.value = draft.label;
  label.addEventListener("input", () => { draft.label = label.value; });
  const build = h("button", { type: "button", class: "button primary", disabled: locked || kb.packages.packages.length === 0,
    title: kb.packages.packages.length === 0 ? "Add at least one package first" : locked ? "A build is running" : "Start a new KB from every listed package: process, build the database twice, compare and validate. It takes a long time." }, "Build a new KB from these packages");
  build.addEventListener("click", () => act(async () => {
    const created = await app.api.createKbPipeline(draft.label);
    draft.label = "";
    return created;
  }));
  clear(el, heading,
    h("p", { class: "explanation", text: "A new KB is built from every package listed here, in the Studio's own work folder. The input folders you name are only copied. Nothing in the existing KB folders changes." }),
    kb.packages.packages.length
      ? h("div", { class: "table-wrap" }, h("table", {}, h("thead", {}, h("tr", {}, h("th", { text: "Package" }), h("th", { text: "Files" }), h("th", { text: "Size" }), h("th"))), h("tbody", {}, rows)))
      : h("div", { class: "empty-state", text: "No packages yet. Add the packages the KB is built from." }),
    shipped.length ? h("div", { class: "quick-add" }, h("span", { class: "subtle", text: "Packages of the input processor module: " }),
      shipped.map(s => h("button", { type: "button", class: "button quiet", disabled: locked, title: `Add the package of the input processor module from ${s.path}`,
        onclick: () => act(() => app.api.addKbPackage(s.name, s.path), `Added ${s.name}`) }, "Add " + s.name))) : null,
    h("div", { class: "title-add" },
      h("label", {}, "Package name", name),
      h("label", {}, "Folder path (it holds an Html folder, usually Word and Metadata too)", path),
      h("div", { class: "action-cluster" }, add)),
    h("div", { class: "panel-actions split-actions" },
      h("label", { class: "grow" }, "Label for the new build", label),
      build),
    h("p", { class: "subtle", text: "On the 150-document corpus each reference database took about eight minutes, and the build makes two. You can leave the page; the job keeps running." }));
}

// ---------------------------------------------------------------- the selected build

function renderBuild() {
  const el = $("#kb-build");
  const d = kb.detail;
  if (!d) {
    clear(el, h("div", { class: "panel-heading" }, h("div", {}, h("p", { class: "step-label", text: "BUILD" }), h("h2", { text: "No build selected" }))),
      h("div", { class: "empty-state", text: "Build a new KB from the packages above, or pick a build from the list." }));
    return;
  }
  clear(el,
    h("div", { class: "panel-heading" },
      h("div", {}, h("p", { class: "step-label", text: "BUILD" }), h("h2", { text: d.label }),
        h("p", { class: "subtle", text: `${d.pipelineId} · made ${dateTime(d.createdAt)} · packages: ${d.packages.join(", ") || "none"}` })),
      h("div", { class: "action-cluster" }, d.selected ? badge("in use by Assign Rules", "green", "Assign Rules reads this build's database right now") : null, badge(STATE_TEXT[d.state] ?? d.state, STATE_TONE[d.state] ?? "neutral", BUILD_STATE_TIP[d.state]))),
    d.busy ? jobView(app, "Working", kb.job, kb.jobLog) : null,
    stepRows(d),
    kb.report ? reportBox() : null,
    d.state === "FAILED" ? h("div", { class: "notice error-notice", text: `The step "${stepName(d.failedStep)}" failed: ${d.steps[d.failedStep]?.message ?? "see the job log"}` }) : null,
    d.next === "run" && !d.busy ? runBlock(d) : null,
    d.next === "approve" && !d.busy ? approveBlock(d) : null,
    d.next === "publish" && !d.busy ? publishBlock(d) : null,
    d.database && !d.busy ? useBlock(d) : null,
    h("div", { class: "panel-actions" },
      h("button", { type: "button", class: "button quiet", disabled: d.busy || d.selected,
        title: d.selected ? "Choose another KB first" : "Deletes this build's files in the Studio's work folder",
        onclick: () => { if (window.confirm(`Delete the files of ${d.pipelineId}? The input packages stay.`)) act(async () => { await app.api.deleteKbPipeline(d.pipelineId); kb.id = null; }, "Build deleted"); } }, "Delete this build")));
}

const stepName = key => STEPS.find(s => s.key === key)?.name ?? key;

function facts(key, e) {
  if (key === "PROCESS" && e.process) return `${number(e.process.documents)} documents, ${number(e.process.rules)} rules, ${e.process.unresolvedReferences} unresolved reference(s)`;
  if (key === "VERIFY" && e.verify) return `${e.verify.tables} tables and ${number(e.verify.rows)} rows compared, ${e.verify.mismatches} mismatch(es)`;
  if (key === "VALIDATE" && e.validate) return `${e.validate.checks} publication checks, ${e.validate.priorValidations} earlier validations passed, ${e.validate.unresolvedReferences} unresolved reference(s), ${e.validate.transferBundles} transfer bundle(s) eligible`;
  return "";
}

function stepRows(d) {
  return h("ol", { class: "step-rows" }, STEPS.map(s => {
    const step = d.steps[s.key];
    const status = step?.status ?? "";
    const text = status === "FAILED" ? step.message : status === "DONE" ? facts(s.key, d.evidence) : status === "RUNNING" ? "Running" : "";
    const hasReport = s.report && d.reports.includes(s.report);
    return h("li", { class: "step-row " + status.toLowerCase() },
      h("span", { class: "step-mark", text: MARK[status] ?? "○", "aria-hidden": "true" }),
      h("div", {}, h("strong", { text: s.name }), text ? h("small", { text }) : null),
      hasReport ? h("button", { type: "button", class: "button quiet", title: "Open the report this step wrote", onclick: () => openReport(d.pipelineId, s.report) }, "Report") : null);
  }));
}

async function openReport(id, key) {
  try {
    const report = await app.api.kbReport(id, key);
    kb.report = { key, ...report };
    render();
  } catch (error) {
    app.notify(error.message);
  }
}

function reportBox() {
  return h("div", { class: "report-box" },
    h("div", { class: "split-actions panel-actions" }, h("strong", { text: kb.report.name }),
      h("button", { type: "button", class: "button quiet", title: "Close the report", onclick: () => { kb.report = null; render(); } }, "Close")),
    h("pre", { class: "job-log report-text", text: kb.report.text + (kb.report.truncated ? "\n… (cut)" : "") }));
}

function runBlock(d) {
  const first = STEPS.find(s => d.steps[s.key]?.status !== "DONE");
  return h("div", { class: "panel-actions split-actions" },
    h("span", { class: "subtle", text: `It continues from "${first ? first.name : ""}". Steps already done are kept.` }),
    h("button", { type: "button", class: "button primary", disabled: anyBusy(), title: "Run the remaining steps of this build. Steps already done are kept.", onclick: () => act(() => app.api.runKbPipeline(d.pipelineId)) }, "Continue the build"));
}

function field(label, control) {
  return h("label", {}, label, control);
}

function approveBlock(d) {
  const reviewer = h("input", { type: "text", maxlength: 100, placeholder: "Your name" });
  const reviewOnly = h("textarea", { rows: 2, maxlength: 1000, placeholder: "For example: both review-only bundles read, left out of use" });
  const conflict = h("textarea", { rows: 2, maxlength: 1000, placeholder: "For example: 20 conflicting components read, all explained" });
  const submit = h("button", { type: "button", class: "button primary", disabled: true }, "Record approval and check");
  const sync = () => {
    draft.reviewer = reviewer.value;
    draft.reviewOnly = reviewOnly.value;
    draft.conflict = conflict.value;
    submit.disabled = !(draft.reviewer.trim() && draft.reviewOnly.trim() && draft.conflict.trim()) || anyBusy();
    submit.title = submit.disabled ? "Fill in your name and both decisions first" : "Write the approval file under your name, then check that the build can be published";
  };
  reviewer.value = draft.reviewer;
  reviewOnly.value = draft.reviewOnly;
  conflict.value = draft.conflict;
  for (const control of [reviewer, reviewOnly, conflict]) control.addEventListener("input", sync);
  submit.addEventListener("click", () => act(() => app.api.approveKbPipeline(d.pipelineId,
    { reviewer: draft.reviewer, reviewOnlyDisposition: draft.reviewOnly, conflictSampleDisposition: draft.conflict })));
  sync();
  return h("div", { class: "approve-block" },
    h("h3", { text: "Approval before publishing" }),
    h("p", { class: "explanation", text: "Publishing makes this build the active one in its own database. Read the validation report and the transfer bundles first. Your name and what you decided are recorded in the approval file; the readiness check then compares its hashes and gates. Do not use double quotes in the texts." }),
    d.bundleKeys.length ? h("details", {}, h("summary", { text: `${d.bundleKeys.length} transfer bundle(s) this approval covers` }), h("pre", { class: "job-log", text: d.bundleKeys.join("\n") })) : null,
    h("div", { class: "title-add" }, field("Reviewer", reviewer), field("Review-only bundles and unresolved references: what you decided", reviewOnly),
      field("Conflict sample: what you checked", conflict)),
    h("div", { class: "action-cluster" }, submit));
}

function publishBlock(d) {
  const confirm = h("input", { type: "text", placeholder: d.pipelineId });
  const submit = h("button", { type: "button", class: "button primary", disabled: true }, "Publish");
  confirm.value = draft.confirm;
  const sync = () => {
    draft.confirm = confirm.value;
    submit.disabled = draft.confirm.trim() !== d.pipelineId || anyBusy();
    submit.title = submit.disabled ? `Type ${d.pipelineId} in the box to enable this` : "Mark this build PUBLISHED and active in its own database";
  };
  confirm.addEventListener("input", sync);
  submit.addEventListener("click", () => act(async () => {
    const result = await app.api.publishKbPipeline(d.pipelineId, { confirm: draft.confirm.trim() });
    draft.confirm = "";
    return result;
  }));
  sync();
  return h("div", { class: "approve-block" },
    h("h3", { text: "Publish" }),
    h("div", { class: "notice success-notice", text: "The readiness check passed: the approval matches the validated database and every publication gate passed." }),
    h("p", { class: "explanation", text: "Publishing marks the build PUBLISHED and active in its own database, and any earlier active build there SUPERSEDED. It does not touch the start-up KB." }),
    h("div", { class: "title-add" }, field(`Type ${d.pipelineId} to confirm`, confirm)),
    h("div", { class: "action-cluster" }, submit));
}

function useBlock(d) {
  const db = d.database;
  const usable = (db.builds ?? []).find(b => b.usable);
  return h("div", { class: "approve-block" },
    h("h3", { text: "Use this KB for Assign Rules" }),
    h("p", { class: "subtle", text: db.found ? `${db.file} · ${number(db.megabytes ?? 0)} MB · ${(db.builds ?? []).map(b => `${b.buildId} ${b.status}`).join(", ")}` : "The database file is missing." }),
    db.error ? h("div", { class: "notice error-notice", text: db.error }) : null,
    h("div", { class: "action-cluster" }, d.selected
      ? badge("In use by Assign Rules", "green", "Assign Rules reads this build's database right now")
      : h("button", { type: "button", class: "button secondary", disabled: !usable,
        title: usable ? "Make Assign Rules read this build's database" : "This database has no build that can be used",
        onclick: () => switchKb({ pipelineId: d.pipelineId }, `Assign Rules now reads ${d.pipelineId}`) },
      usable && usable.status === "VALIDATING" ? "Use it (shadow runs only until published)" : "Use it")));
}
