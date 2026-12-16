// Set Up step 1: open another title, prepare one again, remove one, or add a new package from a folder on this computer.
import { badge, clear, h, number } from "./dom.js";
import { TITLE_STATUS_TIP } from "./tips.js";

const MESSAGE_CHARS = 90;
const shorten = (text, limit) => (text.length > limit ? text.slice(0, limit - 1).trimEnd() + "…" : text);
const lastFolder = path => path.split(/[\\/]/).filter(Boolean).pop() ?? path;

// What was typed and the last message survive the redraws that polling causes.
const draft = { name: "", path: "" };
let report = null;

export function initTitles(app) {
  app.openTitles = () => app.goSetup(1);
}

const detail = (label, value) => h("div", {}, h("dt", { text: label }), h("dd", { text: value }));

export function renderTitlePage(app, el) {
  const { titles, title } = app.state;
  const current = title?.titleId;

  const say = (text, failed) => {
    report = { text, failed };
    app.renderSetup();
  };

  async function open(titleId) {
    report = null;
    await app.selectTitle(titleId);
    app.goSetup(2);
  }

  async function prepareAgain(titleId) {
    try {
      await app.api.prepareTitle(titleId);
      report = null;
      await app.selectTitle(titleId);
    } catch (error) {
      say(error.message, true);
    }
  }

  async function remove(t) {
    try {
      const targets = t.status === "READY" ? await app.api.targets(t.titleId) : [];
      const worked = targets.filter(x => x.stage !== "NEW").length;
      const lost = worked > 0 ? `\n${worked} document(s) have a parent or a result; the Studio forgets them.` : "";
      if (!window.confirm(`Remove "${t.name}"?\nThis deletes its work folder:\n${t.workFolder}${lost}\nThe source folder stays as it is.`)) return;
      await app.api.removeTitle(t.titleId, t.titleId);
      await app.titleRemoved(t.titleId);
      say(`Removed "${t.name}". Its source folder was not touched.`, false);
    } catch (error) {
      say(error.message, true);
    }
  }

  const list = h("ul", { class: "title-list" }, titles.length === 0
    ? h("li", { class: "empty-cell", text: "No title packages yet. Add one below." })
    : titles.map(t => h("li", { class: "title-item" + (t.titleId === current ? " active" : "") },
      h("div", { class: "title-item-main" },
        h("strong", { text: t.name }), " ", badge(t.status.toLowerCase(), t.status === "READY" ? "green" : t.status === "FAILED" ? "red" : "amber", TITLE_STATUS_TIP[t.status]),
        h("small", { text: `${number(t.documents)} documents · ${lastFolder(t.sourcePath)}`, title: t.sourcePath }),
        t.message ? h("small", { class: "error-text", text: shorten(t.message, MESSAGE_CHARS), title: t.message }) : null,
        h("details", { class: "title-more" },
          h("summary", { text: "Details", title: "Show the full source folder, the work folder and the whole message" }),
          h("dl", {},
            detail("Source folder (only read)", t.sourcePath),
            detail("Work folder", t.workFolder),
            t.message ? detail("Message", t.message) : null))),
      h("div", { class: "title-item-actions" },
        h("button", { type: "button", class: "button " + (t.titleId === current ? "secondary" : "primary"), disabled: t.status !== "READY",
          title: t.status !== "READY" ? "Only a ready title can be opened" : t.titleId === current ? "Go on with this title: align its documents with their KB sources" : "Work on this title's documents",
          onclick: () => open(t.titleId) }, t.titleId === current ? "Continue" : "Open"),
        h("button", { type: "button", class: "button quiet", disabled: t.status === "PREPARING",
          title: "Copy and process the source folder again. Ranking results of this title are reset.", onclick: () => prepareAgain(t.titleId) }, "Prepare again"),
        h("button", { type: "button", class: "button quiet danger", disabled: t.status === "PREPARING",
          title: "Delete this title and its work folder. The source folder is never touched.", onclick: () => remove(t) }, "Remove")))));

  const name = h("input", { id: "title-name", type: "text", maxlength: "80", placeholder: "2025 CIRA Compilations", "aria-label": "Title name" });
  const path = h("input", { id: "title-path", type: "text", placeholder: "C:\\Packages\\INPUT_PACKAGE_2025_CIRA_Compilations", "aria-label": "Folder path" });
  name.required = path.required = true;
  name.value = draft.name;
  path.value = draft.path;
  name.addEventListener("input", () => { draft.name = name.value; });
  path.addEventListener("input", () => { draft.path = path.value; });
  const add = h("button", { type: "submit", class: "button primary", title: "Copy the folder into the Studio's work folder (the folder itself is never changed), process it, and list its documents" }, "Add and prepare");
  const form = h("form", { class: "title-add" }, h("label", {}, "Title name", name), h("label", {}, "Folder path", path), add);
  form.addEventListener("submit", async event => {
    event.preventDefault();
    add.disabled = true;
    try {
      const created = await app.api.createTitle(draft.name.trim(), draft.path.trim());
      draft.name = draft.path = "";
      report = { text: "Preparing the title package. This takes a few seconds.", failed: false };
      await app.reloadTitles();
      await app.selectTitle(created.titleId);
    } catch (error) {
      say(error.message, true);
    }
  });

  clear(el,
    h("div", { class: "panel-heading" },
      h("div", {}, h("p", { class: "step-label", text: "STEP 1 OF 2" }), h("h2", { text: "Add or switch the title package" })),
      h("span", { class: "metric-chip", text: title ? title.name : "No title open", title: "The title package the Studio works on" })),
    h("p", { class: "explanation", text: "A title package is a folder with the new documents. Open one that is ready, or add a new one; then align each document with its KB source in step 2." }),
    h("h3", { text: "Available titles" }),
    list,
    h("h3", { text: "Add a title package" }),
    h("p", { class: "subtle" }, "Give the full path of a folder on this computer that holds the new documents: an ", h("code", { text: "Html" }),
      " folder, and usually ", h("code", { text: "Word" }), " and ", h("code", { text: "Metadata" }), " folders beside it. The folder is copied and never changed."),
    form,
    report ? h("div", { class: "title-report " + (report.failed ? "failed" : "passed"), role: "region", "aria-live": "polite", text: report.text }) : null);
}
