// Assign Rules: one scrollable table of the result of every assigned document of the title, with run time and model tokens.
import { clear, dateTime, h, number } from "./dom.js";

const duration = seconds => {
  if (seconds == null) return "—";
  const m = Math.floor(seconds / 60);
  return m >= 60 ? `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, "0")} min` : `${m}:${String(seconds % 60).padStart(2, "0")}`;
};
const share = (part, whole) => (whole ? (100 * part) / whole : null);

const COLUMNS = [
  { key: "code", label: "Document", text: true, tip: "The document. Click its code to open its review." },
  { key: "parentForm", label: "KB source", text: true, tip: "The KB document whose rules the document started from." },
  { key: "items", label: "Items", tip: "Items judged: one per rule placement the run considered (pass 1 and pass 2)." },
  { key: "applied", label: "Applied", tip: "Items that go into the .html file for the CMS." },
  { key: "appliedPct", label: "Applied %", tip: "Applied items as a share of the items judged.", value: r => share(r.applied, r.items), format: v => (v == null ? "—" : v.toFixed(1) + "%") },
  { key: "notApplied", label: "Not applied", tip: "Items left out of the .html file; the next four columns say why." },
  { key: "unsure", label: "Unsure", tip: "Not applied because the model was unsure." },
  { key: "rejected", label: "Rejected", tip: "Not applied because the model rejected the item." },
  { key: "duplicates", label: "Duplicates", tip: "Not applied because the placement repeats an applied one." },
  { key: "otherNotApplied", label: "Other", tip: "Not applied for another reason: unusable answer, no KB rule behind it, rule mapping, confidence policy." },
  { key: "lowApplied", label: "LOW applied", tip: "Applied at LOW confidence: check these." },
  { key: "differ", label: "Differs from engine", tip: "Items where the model and the deterministic engine chose different locations." },
  { key: "markupApplied", label: "Controls applied", tip: "Input controls applied by the markup pass." },
  { key: "markupForReview", label: "Controls for review", tip: "Input controls the markup pass left for review." },
  { key: "suggestions", label: "Suggestions", tip: "Suggestions of other rule types (never applied)." },
  { key: "inputCellsWithoutRule", label: "Cells with no rule", tip: "Input cells, in tables an applied rule touches, that no applied rule touches." },
  { key: "seconds", label: "Run time", tip: "From the start of the first model pass to the end of the last (m:ss). The match and consolidate steps are not counted.", format: duration },
  { key: "promptTokens", label: "Tokens in", tip: "Prompt tokens sent to the model, latest attempt of each pass. A dash means the run database has no data for the run." },
  { key: "completionTokens", label: "Tokens out", tip: "Tokens the model produced, latest attempt of each pass (reasoning included)." },
  { key: "finishedAt", label: "Finished", text: true, tip: "When the run ended.", format: dateTime }
];

const valueOf = (column, row) => (column.value ? column.value(row) : row[column.key]);
const sort = { key: "code", dir: 1 };
// The loaded answer belongs to dataKey (title and mode); an answer for another title is never drawn.
let data = null;
let error = null;
let dataKey = null;
let loadingKey = null;

/** The next draw reads the summary again (the table was opened, or the results may have changed). */
export function forgetSummary() { dataKey = null; data = null; error = null; }

export function renderSummary(app, el) {
  const { title, mode } = app.state;
  if (!title) {
    clear(el, h("div", { class: "empty-state", text: "Open a title package first." }));
    return;
  }
  const key = `${title.titleId}|${mode}`;
  if (dataKey !== key && loadingKey !== key) {
    loadingKey = key;
    app.api.resultsSummary(title.titleId, mode)
      .then(result => ({ result, message: null }), e => ({ result: null, message: e.message }))
      .then(({ result, message }) => {
        if (loadingKey !== key) return;
        loadingKey = null;
        data = result;
        error = message;
        dataKey = key;
        if (app.state.summary) renderSummary(app, el);
      });
  }
  const current = dataKey === key;
  const rows = current ? data?.documents ?? [] : [];
  const refresh = h("button", { type: "button", class: "button secondary", disabled: !current, title: "Read the results of all documents again", onclick: () => { forgetSummary(); renderSummary(app, el); } }, "Refresh");
  const csv = h("button", { type: "button", class: "button secondary", disabled: !rows.length, title: "Save this table as a CSV file", onclick: () => download(title.titleId, rows, data.totals ?? {}) }, "Download CSV");
  const close = h("button", { type: "button", class: "button quiet", title: "Back to the steps of the current document", onclick: () => app.go(app.state.step) }, "Close");
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "ALL DOCUMENTS" }), h("h2", { text: `Assignment results of ${title.name}` })),
    h("div", { class: "summary-actions" }, h("span", { class: "metric-chip", text: `${number(rows.length)} ${rows.length === 1 ? "document" : "documents"}` }), refresh, csv, close));
  if (!current) {
    clear(el, heading, h("div", { class: "empty-state", text: "Reading the results…" }));
    return;
  }
  if (error) {
    clear(el, heading, h("div", { class: "empty-state", text: error }));
    return;
  }
  const waiting = data.waiting ?? [];
  clear(el, heading,
    h("p", { class: "subtle", text: "One row per document that has a result. Click a column heading to sort. The table is read when it opens; press Refresh after a run finishes. This page is read only; nothing is changed here." }),
    rows.length ? table(app, el, rows, data.totals ?? {}) : h("div", { class: "empty-state", text: "No document has a result yet. Assign rules in step 1." }),
    waiting.length ? h("p", { class: "subtle", title: waiting.map(w => `${w.code} (${String(w.stage).replaceAll("_", " ").toLowerCase()})`).join("\n"),
      text: `${number(waiting.length)} ${waiting.length === 1 ? "document has" : "documents have"} no result yet: ${waiting.slice(0, 12).map(w => w.code).join(", ")}${waiting.length > 12 ? ", …" : ""}` }) : null);
}

function table(app, el, rows, totals) {
  const sorted = [...rows].sort((a, b) => {
    const column = COLUMNS.find(c => c.key === sort.key) ?? COLUMNS[0];
    const x = valueOf(column, a);
    const y = valueOf(column, b);
    if (x == null && y == null) return 0;
    if (x == null) return 1;
    if (y == null) return -1;
    return (column.text ? String(x).localeCompare(String(y), undefined, { numeric: true }) : x - y) * sort.dir;
  });
  const head = COLUMNS.map((c, i) => h("th", {
    class: (c.text ? "" : "num ") + (i === 0 ? "sticky-col" : ""), title: c.tip, tabindex: "0", dataset: { key: c.key },
    "aria-sort": sort.key === c.key ? (sort.dir === 1 ? "ascending" : "descending") : "none",
    onclick: () => resort(c.key, app, el), onkeydown: event => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); resort(c.key, app, el); } }
  }, c.label));
  const body = sorted.map(row => h("tr", {}, COLUMNS.map((c, i) => {
    const v = valueOf(c, row);
    const shown = c.format ? c.format(v) : c.text ? (v ?? "—") : v == null ? "—" : number(v);
    const content = i === 0
      ? h("button", { type: "button", class: "link-button", title: `Open the review of ${row.code}`, onclick: () => app.openResult(row.code).catch(e => app.notify(e.message)) }, shown)
      : shown;
    return h("td", { class: (c.text ? "" : "num ") + (i === 0 ? "sticky-col" : "") }, content);
  })));
  const total = { ...totals, code: `All ${rows.length} documents`, appliedPct: share(totals.applied, totals.items) };
  const foot = COLUMNS.map((c, i) => {
    const v = c.key === "appliedPct" ? total.appliedPct : total[c.key];
    const shown = i === 0 ? total.code : c.key === "appliedPct" ? c.format(v)
      : c.key === "seconds" ? duration(v) : c.text || v == null ? "" : number(v);
    return h("td", { class: (c.text ? "" : "num ") + (i === 0 ? "sticky-col" : "") }, shown);
  });
  return h("div", { class: "summary-scroll", tabindex: "0", role: "region", "aria-label": "Assignment results of all documents; scroll to see more" },
    h("table", { class: "summary-table" }, h("thead", {}, h("tr", {}, head)), h("tbody", {}, body), h("tfoot", {}, h("tr", {}, foot))));
}

/** Sorts again and keeps the scroll position and the keyboard focus on the heading that was used. */
function resort(key, app, el) {
  const box = el.querySelector(".summary-scroll");
  const [top, left] = [box?.scrollTop ?? 0, box?.scrollLeft ?? 0];
  if (sort.key === key) sort.dir = -sort.dir;
  else Object.assign(sort, { key, dir: COLUMNS.find(c => c.key === key)?.text ? 1 : -1 });
  renderSummary(app, el);
  const fresh = el.querySelector(".summary-scroll");
  if (fresh) {
    fresh.scrollTop = top;
    fresh.scrollLeft = left;
  }
  el.querySelector(`th[data-key="${key}"]`)?.focus({ preventScroll: true });
}

/** The table as a CSV file: the raw values, one row per document and a totals row. A text that starts like a formula gets a leading quote. */
function download(titleId, rows, totals) {
  const safe = v => (typeof v === "string" && /^[=+\-@\t\r]/.test(v) ? "'" + v : v);
  const cell = v => {
    const text = v == null ? "" : String(safe(v));
    return /[",\r\n]/.test(text) ? `"${text.replaceAll('"', '""')}"` : text;
  };
  const line = values => values.map(cell).join(",");
  const lines = [line(COLUMNS.map(c => c.label))];
  for (const row of rows) lines.push(line(COLUMNS.map(c => { const v = valueOf(c, row); return typeof v === "number" && c.key === "appliedPct" ? v.toFixed(1) : v; })));
  lines.push(line(COLUMNS.map((c, i) => i === 0 ? `All ${rows.length} documents` : c.key === "appliedPct" ? share(totals.applied, totals.items)?.toFixed(1) : c.text ? "" : totals[c.key])));
  const url = URL.createObjectURL(new Blob(["\uFEFF" + lines.join("\r\n") + "\r\n"], { type: "text/csv;charset=utf-8" }));
  const link = h("a", { href: url, download: `${titleId}-results-summary.csv` });
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
