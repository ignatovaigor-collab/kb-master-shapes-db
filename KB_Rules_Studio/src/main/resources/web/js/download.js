// Assign Rules step 3: write the Knowledge Coach CMS import file for the run and download it.
import { badge, clear, h, number } from "./dom.js";
import { downloadDetails, how } from "./explain.js";
import { fileLocation } from "./files.js";
import { hasResult, runOf } from "./mode.js";

const NIL = "00000000-0000-0000-0000-000000000000";
// What is known about the export of the shown run; the server keeps only the file, so a reload shows the download link only.
let cache = { key: null, exists: null, summary: null, busy: false };

export function renderDownload(app, el) {
  const { target, result, title } = app.state;
  const heading = h("div", { class: "panel-heading" },
    h("div", {}, h("p", { class: "step-label", text: "STEP 3 OF 3" }), h("h2", { text: "Download for the Knowledge Coach CMS" })),
    result ? h("span", { class: "metric-chip", text: `${number(result.summary.applied)} rules`, title: "Rules applied to this document; they all go into the file" }) : null);
  const mode = app.state.mode;
  if (!result || !target || !hasResult(target, mode)) {
    clear(el, heading, h("div", { class: "empty-state", text: "Assign rules first." }));
    return;
  }
  const key = `${title.titleId}|${target.code}|${mode}|${runOf(target, mode)}`;
  if (cache.key !== key) {
    cache = { key, exists: null, summary: null, busy: false };
    app.api.exportExists(title.titleId, target.code, mode).then(ok => {
      if (cache.key === key) { cache.exists = ok; renderDownload(app, el); }
    }).catch(() => {});
  }
  const create = h("button", { type: "button", class: "button primary", disabled: cache.busy,
    title: "Write the clean document's HTML with the applied rules in its rules script. The original is not changed." }, cache.exists ? "Create the file again" : "Create the CMS file");
  create.addEventListener("click", async () => {
    cache.busy = true;
    renderDownload(app, el);
    try {
      cache.summary = await app.api.exportCms(title.titleId, target.code, mode);
      cache.exists = true;
    } catch (error) {
      app.notify(error.message);
    }
    cache.busy = false;
    renderDownload(app, el);
  });
  const s = cache.summary;
  const by = result.summary.appliedByPass ?? {};
  clear(el, heading,
    h("p", { class: "explanation", text: "The file is the clean target HTML with its rules script filled in with the applied rules, and with the applied input controls and child rows. The original document is not changed. Import it into the Knowledge Coach CMS." }),
    how("download", "What is in the file and what to check", downloadDetails(result)),
    h("p", {}, `${number(result.summary.applied)} applied items go into the file: ${number(by.PLACEMENT ?? 0)} from pass 1 and ${number(by.EXTENSION ?? 0)} from pass 2. `,
      `${number(result.summary.items - result.summary.applied)} items are left out (see the Review step).`),
    s ? summaryView(s) : null,
    fileLocation(app, "export", "CMS file"),
    h("div", { class: "panel-actions split-actions" },
      cache.exists === null ? h("span", { class: "subtle", text: "Checking for an earlier file…" }) : h("span", { class: "subtle", text: cache.exists ? "A file for this run is ready." : "No file for this run yet." }),
      h("div", { class: "action-cluster" },
        cache.exists ? h("a", { class: "button secondary", href: app.api.exportUrl(title.titleId, target.code, mode), download: "", title: "Download the file created for this run, ready to import into the Knowledge Coach CMS" }, "Download HTML") : null,
        create)));
}

function summaryView(s) {
  const nilLandlord = typeof s.targetLandlord === "string" && s.targetLandlord.endsWith(NIL);
  return h("div", { class: "export-summary" },
    h("div", { class: "kpis" }, kpi(number(s.rulesExported), "rules exported"), kpi(number(s.placeholders), "references left as placeholders"), kpi(number(s.rulesWithPlaceholders), "rules with a placeholder")),
    s.placeholders > 0 ? h("div", { class: "notice info-notice" },
      `${number(s.placeholders)} parameters could not be tied to an object id in the clean HTML. They carry the nil id ${NIL}, so an analyst can find and finish them in the CMS.`,
      Object.keys(s.placeholdersByRole ?? {}).length ? h("small", { class: "block", text: "By role: " + Object.entries(s.placeholdersByRole).map(([r, n]) => `${r} ${n}`).join(", ") }) : null) : null,
    s.foreignObjectReferencesResolved > 0 ? h("div", { class: "notice info-notice" },
      `${number(s.foreignObjectReferencesResolved)} parameters pointed into another form. They now name the same cell in this title's new edition of that form, found by matching it with the KB form (see the Review step).`,
      Object.keys(s.foreignObjectResolvedByRole ?? {}).length ? h("small", { class: "block", text: "By role: " + Object.entries(s.foreignObjectResolvedByRole).map(([r, n]) => `${r} ${n}`).join(", ") }) : null) : null,
    s.foreignObjectReferencesKeptFromKbSource > 0 ? h("div", { class: "notice info-notice" },
      `${number(s.foreignObjectReferencesKeptFromKbSource)} parameters point into another form. They keep the reference of the KB source (form and object), so check that it still names the right object in the new edition of that form.`,
      Object.keys(s.foreignObjectReferencesByRole ?? {}).length ? h("small", { class: "block", text: "By role: " + Object.entries(s.foreignObjectReferencesByRole).map(([r, n]) => `${r} ${n}`).join(", ") }) : null) : null,
    nilLandlord ? h("div", { class: "notice error-notice", text: "No Metadata sidecar was found for the document, so the form identifier is the nil identifier. Check the package's Metadata folder before importing." }) : null,
    markupNotice(s.markup),
    h("p", { class: "subtle" }, "File: ", h("code", { text: s.fileName }), " · target form ", h("code", { text: s.targetLandlord ?? "" })));
}

const SKIP_WORD = { CELL_NOT_FOUND: "cell not found in the HTML", CELL_NOT_EMPTY: "cell already shows text", CELL_HAS_CONTROL: "cell already has a control",
  NO_CLONE_SOURCE: "no KB drop-down to copy (give the KB once)", UNKNOWN_KIND: "unknown kind", ROW_NOT_FOUND: "row not found in the HTML", ROW_ALREADY_CHILD: "row is already a child" };

/** What pass 4 wrote into the file and what it left alone; null for a run without a markup pass. */
function markupNotice(m) {
  if (!m) return null;
  const skipped = [...Object.entries(m.controlsSkipped ?? {}), ...Object.entries(m.rowsSkipped ?? {})].filter(([, n]) => n > 0);
  return h("div", { class: "notice info-notice" },
    `${number(m.controlsWritten)} input controls and ${number(m.rowsMadeChildren)} child rows were written into the file. ${number(m.entriesForReview)} proposed entries were not applied; they are listed in the Review step.`,
    skipped.length ? h("small", { class: "block", text: "Not written although applied: " + skipped.map(([k, n]) => `${SKIP_WORD[k] ?? k} ${n}`).join(", ") }) : null);
}

const kpi = (value, label) => h("div", { class: "kpi" }, h("strong", { text: value }), h("span", { text: label }));
