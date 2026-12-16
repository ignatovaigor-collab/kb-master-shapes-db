// Set Up step 2: choose a document from the list, confirm its KB source, and rank the whole package when that saves time.
import { badge, clear, h, number } from "./dom.js";
import { batchBox, renderSource, stageBadge, statusTrail } from "./source.js";
import { STAGE_TIP } from "./tips.js";

const confirmed = t => t.parentMode === "CONFIRMED" && ["PARENT_CONFIRMED", "ASSIGNING", "ASSIGNED", "FAILED"].includes(t.stage);

const sourceText = t => (t.stage === "NO_VALID_PARENT" ? "No valid source" : t.parentForm
  ? `${t.parentForm} (${t.parentMode === "CONFIRMED" ? "confirmed" : "recommended"})` : "—");

const summary = (label, value, note) => h("div", { class: "summary-card", title: note }, h("strong", {}, value), h("span", { text: label }));

// Whether the filter box is ticked and which sections are open survive the redraws that polling causes; null means "decide from the data".
let notConfirmedOnly = false;
let rankOpen = null;
let overviewOpen = false;

export function renderAlign(app, el) {
  const { title, targets, code, target } = app.state;
  const heading = count => h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "STEP 2 OF 2" }), h("h2", { text: "Align the parent document to each target" })),
    count === null ? null : h("span", { class: "metric-chip", text: `${number(count)} documents`, title: "How many documents the title package holds" }));
  if (!title) {
    clear(el, heading(null), h("div", { class: "empty-state" }, "No title package yet. ",
      h("button", { type: "button", class: "button primary", onclick: () => app.goSetup(1) }, "Add a title package")));
    return;
  }
  if (title.status === "PREPARING") {
    clear(el, heading(null), h("div", { class: "notice info-notice", text: `Preparing ${title.name}: copying the package and running the input package processor…` }));
    return;
  }
  if (title.status === "FAILED") {
    clear(el, heading(null), h("div", { class: "notice error-notice", text: `Preparing ${title.name} failed: ${title.message ?? "see the job log"}` }),
      h("button", { type: "button", class: "button secondary", onclick: () => app.goSetup(1) }, "Open the title list"));
    return;
  }

  const ready = targets.filter(confirmed);
  const counts = [
    [ready.length, "confirmed", "green", "The KB source is confirmed: rules can be assigned"],
    [targets.filter(t => t.stage === "PARENT_RANKED").length, "ranked, not confirmed", "blue", "Ranked, but nobody confirmed the top source yet"],
    [targets.filter(t => t.stage === "NEW").length, "not ranked", "neutral", "Not ranked yet"],
    [targets.filter(t => t.stage === "NO_VALID_PARENT").length, "no valid source", "amber", "An analyst declared that no KB document is a valid source"]
  ].filter(([n]) => n > 0).map(([n, text, tone, tip]) => badge(`${number(n)} ${text}`, tone, tip));
  const fill = h("i");
  fill.style.width = targets.length ? Math.round(100 * ready.length / targets.length) + "%" : "";

  const select = async (to, scrollTo) => {
    try {
      await app.selectTarget(to);
      if (scrollTo) document.querySelector(scrollTo)?.scrollIntoView({ behavior: "smooth", block: "start" });
    } catch (error) {
      app.notify(error.message);
    }
  };
  const docs = targets.filter(t => !notConfirmedOnly || !confirmed(t) || t.code === code);
  const at = docs.findIndex(t => t.code === code);
  const step = by => select(docs[at + by].code);
  const dropdown = h("select", { "aria-label": "Document", title: "Choose the document whose KB source you want to see or confirm. The status of each is shown next to it.",
    onchange: event => select(event.target.value) },
  docs.map(t => h("option", { value: t.code, selected: t.code === code }, `${t.code} · ${statusTrail(t).join(" → ")}`)));
  const only = h("input", { type: "checkbox", checked: notConfirmedOnly });
  only.addEventListener("change", () => { notConfirmedOnly = only.checked; app.renderSetup(); });
  const switcher = h("div", { class: "doc-cell align-top" }, h("span", { text: "Document" }),
    h("div", { class: "doc-switch" },
      h("button", { type: "button", class: "button quiet", disabled: at <= 0, title: "The previous document in the list", "aria-label": "Previous document", onclick: () => step(-1) }, "‹"),
      dropdown,
      h("button", { type: "button", class: "button quiet", disabled: at < 0 || at >= docs.length - 1, title: "The next document in the list", "aria-label": "Next document", onclick: () => step(1) }, "›")),
    h("label", { class: "assigned-only", title: "List only the documents whose KB source is not confirmed yet" }, only, "Not confirmed only"));

  const nextOpen = () => {
    const i = targets.findIndex(t => t.code === code);
    return [...targets.slice(i + 1), ...targets.slice(0, Math.max(i, 0))].find(t => !confirmed(t));
  };
  const upcoming = nextOpen();
  const detail = h("section", { class: "align-detail", "aria-label": "KB source of the selected document" });
  renderSource(app, detail, { next: upcoming && upcoming.code !== code ? () => app.selectTarget(upcoming.code) : null });

  const rankAuto = Boolean(app.state.batch) || targets.some(t => t.stage === "NEW");
  const ranking = h("details", { class: "how align-section", open: rankOpen ?? rankAuto },
    h("summary", { text: "Rank the whole package", title: "Rank every document in one job instead of one by one" }), batchBox(app, title, targets));
  ranking.addEventListener("toggle", () => { rankOpen = ranking.open; });

  const rows = targets.map(t => h("tr", { class: t.code === code ? "selected" : "", onclick: () => select(t.code, ".align-top") },
    h("td", {}, h("strong", { text: t.code })), h("td", {}, stageBadge(t.stage)), h("td", { text: sourceText(t) })));
  const overview = h("details", { class: "how align-section", open: overviewOpen },
    h("summary", { text: "Overview of all documents", title: "Every document with its status and KB source; click a row to open it" }),
    h("div", { class: "table-wrap" }, h("table", { class: "align-table" },
      h("thead", {}, h("tr", {}, ["Document", "Status", "KB source"].map(text => h("th", { text })))),
      h("tbody", {}, rows))));
  overview.addEventListener("toggle", () => { overviewOpen = overview.open; });

  const goOn = async () => {
    try {
      if (!target || !confirmed(target)) await app.selectTarget(ready[0].code);
      app.go(1);
    } catch (error) {
      app.notify(error.message);
    }
  };
  const open = targets.length - ready.length;

  clear(el, heading(targets.length),
    h("div", { class: "align-counts" }, counts, h("span", { class: "subtle", text: `${number(ready.length)} of ${number(targets.length)} confirmed` })),
    h("div", { class: "progress", role: "progressbar", "aria-label": "Documents with a confirmed KB source" }, fill),
    switcher,
    target ? h("div", { class: "summary-grid" },
      summary("Stage", stageBadge(target.stage), STAGE_TIP[target.stage]),
      summary("KB source", sourceText(target), "The KB document whose rules this document starts from. 'Recommended' means nobody has confirmed it yet."),
      summary("Clean HTML", target.htmlPath ? "found" : "not found", target.htmlPath ? "The document's clean HTML file was found, so the CMS file can be created." : "The export needs exactly one HTML file whose name starts with the form code.")) : null,
    target?.message ? h("div", { class: "notice " + (target.stage === "FAILED" ? "error-notice" : "info-notice"), text: target.message }) : null,
    detail,
    ranking,
    overview,
    h("div", { class: "panel-actions split-actions" },
      h("span", { class: "subtle", text: ready.length === 0 ? "Confirm at least one KB source to go on." : open > 0 ? `${number(open)} documents still need a source. You can go on with the ${number(ready.length)} that are confirmed.` : "Every document has a source." }),
      h("button", { type: "button", class: "button primary", disabled: ready.length === 0,
        title: ready.length === 0 ? "No document has a confirmed KB source yet" : "Go to Assign Rules with a document whose source is confirmed", onclick: goOn }, "Continue to Assign Rules")));
}
