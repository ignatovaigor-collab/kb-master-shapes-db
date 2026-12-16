// The Manage Instructions workspace: the Prompts panel and the Rule Cards panel, with versions, checks and an audit log.
import { api } from "./api.js";
import { $, badge, clear, dateTime, h, number } from "./dom.js";
import { itemEditor } from "./instreditor.js";

let appRef = null;
const view = { status: null, lists: { prompts: [], cards: [] }, selected: { prompts: null, cards: null }, items: { prompts: null, cards: null }, missing: [],
  filter: "", audit: [], check: null, importer: "", transfer: { file: null, fileName: "", preview: null, message: null, activateNew: false } };

export function initInstructions(app) {
  appRef = app;
}

const notify = (text, kind = "error") => appRef.notify(text, kind);

/** Reads everything again and draws the three areas; the address becomes #instructions. */
export async function showInstructions() {
  if (appRef?.state.workspace === "instr") history.replaceState(null, "", "#instructions");
  try {
    await load();
  } catch (error) {
    clear($("#instr-about"), h("div", { class: "notice error-notice", text: "The instructions could not be read: " + error.message }));
    return;
  }
  render();
}

export function leaveInstructions() {
  // Nothing polls here.
}

async function load() {
  view.status = await api.instructions();
  view.lists.prompts = await api.instructionItems("prompts");
  view.lists.cards = await api.instructionItems("cards");
  view.missing = await api.missingInstructionCards();
  view.audit = await api.instructionAudit();
  for (const kind of ["prompts", "cards"]) {
    const key = view.selected[kind];
    view.items[kind] = key ? await api.instructionItem(kind, key).catch(() => null) : null;
  }
}

async function select(kind, key) {
  view.selected[kind] = key;
  view.items[kind] = await api.instructionItem(kind, key);
  renderPanel(kind);
}

async function reloadItem(kind, key) {
  await load();
  view.selected[kind] = key;
  view.items[kind] = await api.instructionItem(kind, key);
  render();
}

function render() {
  renderAbout();
  renderPanel("prompts");
  renderPanel("cards");
  renderAudit();
}

function renderAbout() {
  const status = view.status;
  const name = h("input", { type: "text", maxlength: 100, placeholder: "Your name", "aria-label": "Your name", title: "Recorded in the audit log with the import" });
  name.value = view.importer;
  name.addEventListener("input", () => { view.importer = name.value; });
  const promptsReady = status.prompts >= 4;
  const importButton = h("button", { type: "button", class: "button primary", title: "Make version 1 of each of the four prompts from the program's built-in ones. Nothing is changed in those. The rule cards are not imported: create them below.",
    onclick: async () => {
      if (!name.value.trim()) { notify("Fill in your name first", "info"); return; }
      try {
        const result = await api.importInstructions(name.value.trim());
        notify(`Imported ${result.importedPrompts} prompt(s)`, "success");
        await showInstructions();
      } catch (error) {
        notify(error.message);
      }
    } }, "Import the prompts");
  const check = h("button", { type: "button", class: "button secondary", title: "Check the active prompts and rule cards the way a run reads them. No model is called.",
    onclick: async () => {
      try {
        view.check = await api.checkInstructions();
      } catch (error) {
        view.check = { ok: false, errors: [error.message] };
      }
      renderAbout();
    } }, "Check the active instructions");
  const missing = status.missingCards ?? 0;
  clear($("#instr-about"),
    h("p", { class: "subtle", text: "The prompts and rule cards the model is given, kept in versions in the Studio's own database. Every Assign Rules run uses the active ones. A rule's identity, name and parameters come from the rule catalog; its card holds the guidance." }),
    promptsReady
      ? h("p", {}, badge("prompts imported", "green", "Version 1 of each prompt exists"), ` ${status.prompts} prompts, ${status.cards} active rule cards`)
      : h("div", { class: "notice info-notice" }, "The prompts are not imported yet. Import them to start.", name, importButton),
    missing && promptsReady ? h("p", {}, badge(`${missing} without a card`, "amber", "These catalog rules have no active card, so pass 3 is never offered them. See the Rule Cards panel.")) : null,
    promptsReady ? h("p", {}, h("label", {}, "Your name (for drafts and imports) ", name)) : null,
    promptsReady ? check : null,
    view.check ? checkResult(view.check) : null);
}

const PROMPT_NAMES = { PLACEMENT: "Judge prompt (pass 1)", EXTENSION: "Extend prompt (pass 2)", SUGGESTION: "Suggest prompt (pass 3)", MARKUP: "Markup prompt (pass 4)" };

function checkResult(result) {
  if (!result.ok) {
    return h("div", { class: "notice error-notice" },
      h("strong", { text: "The instructions do not pass the check. " }), (result.errors ?? []).join(" · "), closeButton());
  }
  const edited = Object.entries(result.prompts ?? {}).filter(([, p]) => p.checked && !p.sameAsBuiltIn)
    .map(([key]) => h("li", {}, `${PROMPT_NAMES[key] ?? key}: differs from the program's current text (edited, or copied from an older one); version ${view.lists.prompts.find(p => p.key === key)?.activeVersionNo ?? "?"} is active`));
  return h("div", { class: "notice success-notice" },
    h("strong", { text: "The instructions pass the check." }),
    h("p", { text: `All ${number(result.cards)} rule cards can be read and the 4 prompts are present. No model was called.` }),
    edited.length ? h("p", { text: "Prompts that differ from the program's current text:" }) : null,
    edited.length ? h("ul", {}, edited) : null,
    closeButton());
}

function closeButton() {
  return h("button", { type: "button", class: "button quiet", title: "Hide this result", onclick: () => { view.check = null; renderAbout(); } }, "Close");
}

function renderPanel(kind) {
  const el = $(kind === "prompts" ? "#instr-prompts" : "#instr-cards");
  const title = kind === "prompts" ? "Prompts" : "Rule Cards";
  const list = view.lists[kind];
  const heading = h("div", { class: "panel-heading" }, h("div", {}, h("h2", { text: title })),
    h("span", { class: "metric-chip", text: `${number(list.length)} ${kind === "prompts" ? "prompts" : "cards"}` }));
  if (kind === "prompts" && view.status.prompts < 4) {
    clear(el, heading, h("div", { class: "empty-state", text: "Import the prompts first (left)." }));
    return;
  }
  const item = view.items[kind];
  clear(el, heading, kind === "cards" ? transferBox() : null, kind === "cards" ? missingBox() : null, kind === "cards" ? cardSearch() : null, listBox(kind), item
    ? itemEditor({ kind, item, notify, reload: key => reloadItem(kind, key) })
    : h("div", { class: "empty-state", text: kind === "prompts" ? "Choose a prompt to read or change it." : "Choose a rule card to read or change it." }));
}

const STATUS_TIP = {
  NEW: "The rule has no version yet: it would get version 1, not active",
  CHANGED: "The text differs from every stored version: it would be saved as a new version, not active",
  SAME: "A stored version already has this text: nothing to do",
  REJECTED: "Not imported"
};

/** Export of the active cards to a file, and import of such a file: a preview first, then new versions that are never activated. */
function transferBox() {
  const t = view.transfer;
  const exportLink = h("a", { class: "button secondary", href: api.exportCardsUrl, download: "",
    title: "Download the active text of every rule card as a JSON file. It holds the business's card text: keep it out of git and shared folders." }, "Export the active cards");
  const who = h("input", { type: "text", maxlength: 100, placeholder: "Your name", "aria-label": "Your name", title: "Recorded in the audit log with the import" });
  who.value = view.importer;
  who.addEventListener("input", () => { view.importer = who.value; });
  const picker = h("input", { type: "file", accept: ".json,application/json", "aria-label": "Rule cards file to import" });
  picker.addEventListener("change", async () => {
    const chosen = picker.files[0];
    if (!chosen) return;
    try {
      t.file = JSON.parse(await chosen.text());
      t.fileName = chosen.name;
      t.preview = null;
      t.message = { kind: "info", text: "File read. Fill in your name and press \"Preview the import\": nothing is saved yet." };
    } catch {
      t.file = null;
      t.fileName = "";
      t.message = { kind: "error", text: "The file is not valid JSON" };
    }
    renderPanel("cards");
  });
  const activate = h("input", { type: "checkbox", checked: t.activateNew });
  activate.addEventListener("change", () => { t.activateNew = activate.checked; t.preview = null; renderPanel("cards"); });
  const run = async apply => {
    if (!view.importer.trim()) {
      t.message = { kind: "error", text: "Fill in your name first" };
      renderPanel("cards");
      return;
    }
    try {
      const result = await api.importCards(view.importer.trim(), t.file, apply, t.activateNew);
      if (apply) {
        const text = `Saved ${result.created} new version(s); ${result.activated} made active.`
          + (result.activationError ? ` ${result.activationError}` : result.activated ? "" : " None is active yet: open a card to read and activate its new version.");
        notify(text, result.activationError ? "error" : "success");
        t.file = null;
        t.fileName = "";
        t.preview = null;
        t.message = { kind: result.activationError ? "error" : "success", text };
        await load();
        render();
      } else {
        t.preview = result;
        t.message = null;
        renderPanel("cards");
      }
    } catch (error) {
      t.message = { kind: "error", text: error.message };
      renderPanel("cards");
    }
  };
  const p = t.preview;
  const writable = p ? p.new + p.changed : 0;
  const rows = p ? p.items.map(i => h("tr", {},
    h("td", { text: `${i.name || i.ruleId} (${i.ruleId})` }),
    h("td", {}, badge(i.status.toLowerCase(), { NEW: "green", CHANGED: "blue", SAME: "neutral", REJECTED: "red" }[i.status], STATUS_TIP[i.status])),
    h("td", { text: i.detail }))) : [];
  return h("details", { class: "how", open: Boolean(t.file) },
    h("summary", { text: "Export and import of rule cards" }),
    h("p", { class: "subtle", text: "Export keeps a copy of the active card texts outside the Studio's database. Import reads such a file: it first shows what would happen to each card, then saves the new texts as new versions. It never changes or deletes a version and activates nothing by itself; activate a version yourself after reading it, or tick the box below to also activate the cards of rules that have no card yet (the whole set is checked once, and nothing is activated if the check fails)." }),
    h("div", { class: "action-cluster" }, exportLink, picker),
    h("label", {}, "Your name ", who),
    h("label", { class: "example-choice", title: "Only for rules that have no version at all. A card of a rule that already has versions is never activated by an import." }, activate, " Also activate the cards of rules that have no card yet"),
    t.file ? h("p", { class: "subtle", text: `File: ${t.fileName} (${(t.file.cards ?? []).length} cards)` }) : null,
    t.message ? h("div", { class: `notice ${t.message.kind}-notice`, role: "status", text: t.message.text }) : null,
    t.file ? h("div", { class: "action-cluster" },
      h("button", { type: "button", class: "button secondary", title: "Check the file against the rule catalog and the stored versions. Nothing is saved.", onclick: () => run(false) }, "Preview the import"),
      p ? h("button", { type: "button", class: "button primary", disabled: writable === 0,
        title: "Save every NEW and CHANGED card as a new version. Only NEW ones become active, and only when the box above is ticked.", onclick: () => run(true) }, `Save ${writable} new version(s)`) : null) : null,
    p ? h("p", { class: "subtle", text: `${p.new} new, ${p.changed} changed, ${p.same} same, ${p.rejected} rejected.` + (t.activateNew ? ` ${p.willActivate} would be made active.` : "") }) : null,
    p ? (p.warnings ?? []).map(w => h("div", { class: "notice info-notice", text: w })) : null,
    p ? h("div", { class: "table-wrap" }, h("table", { class: "instr-versions" },
      h("thead", {}, h("tr", {}, ["Rule", "What", "Detail"].map(x => h("th", { text: x })))), h("tbody", {}, rows))) : null);
}

/** The catalog rules without an active card: a run never offers them in pass 3. A draft is made from the catalog and written by a person. */
function missingBox() {
  if (!view.missing.length) return null;
  const make = async rule => {
    if (!view.importer.trim()) { notify("Fill in your name first (left)", "info"); return; }
    try {
      await api.createCardDraft(rule.key, view.importer.trim());
      notify(`A draft card for ${rule.name} was saved; write it, then save and activate it`, "success");
      await load();
      view.selected.cards = rule.key;
      view.items.cards = await api.instructionItem("cards", rule.key);
      render();
    } catch (error) {
      notify(error.message);
    }
  };
  const rows = view.missing.map(rule => h("li", { class: "instr-missing" },
    h("span", { text: `${rule.name} (${rule.key})` }),
    h("small", { class: "subtle", text: rule.category }),
    rule.hasDraft
      ? h("button", { type: "button", class: "button quiet", title: "A draft waits for its text: open it", onclick: () => select("cards", rule.key).catch(error => notify(error.message)) }, "Open draft")
      : h("button", { type: "button", class: "button quiet", title: "Save a skeleton made from the rule catalog as version 1. It is not used until you write it and activate it.", onclick: () => make(rule) }, "Create card")));
  return h("details", { class: "how", open: true },
    h("summary", { text: `Catalog rules without a card (${view.missing.length})` }),
    h("p", { class: "subtle", text: "These rules are left out of the rule cards file the model gets, so pass 3 never offers them; passes 1 and 2 still know them from the catalog. Create a draft, write its guidance and binding, then activate it." }),
    h("ul", { class: "instr-list instr-scroll" }, rows));
}

function cardSearch() {
  const input = h("input", { type: "search", placeholder: "Find a rule card", "aria-label": "Find a rule card", title: "Filter the cards by name" });
  input.value = view.filter;
  input.addEventListener("input", () => {
    view.filter = input.value;
    const box = $("#instr-card-list");
    if (box) clear(box, cardRows());
  });
  return input;
}

function listBox(kind) {
  return kind === "prompts"
    ? h("ul", { class: "instr-list" }, view.lists.prompts.map(row("prompts")))
    : h("ul", { class: "instr-list instr-scroll", id: "instr-card-list" }, cardRows());
}

function cardRows() {
  const needle = view.filter.trim().toLowerCase();
  return view.lists.cards.filter(c => !needle || c.name.toLowerCase().includes(needle)).map(row("cards"));
}

const row = kind => entry => {
  const selected = view.selected[kind] === entry.key;
  const detail = kind === "prompts" ? entry.usedBy : entry.key;
  return h("li", {}, h("button", { type: "button", class: "instr-row" + (selected ? " active" : ""), "aria-pressed": selected ? "true" : "false",
    title: kind === "prompts" ? `${entry.name}, used by ${entry.usedBy}` : `${entry.name} (${entry.key})`,
    onclick: () => select(kind, entry.key).catch(error => notify(error.message)) },
  h("span", { class: "instr-row-name", text: entry.name }),
  h("small", { class: "subtle", text: detail }),
  h("span", { class: "instr-row-badges" },
    entry.activeVersionNo ? badge("v" + entry.activeVersionNo, entry.versions > 1 ? "blue" : "neutral", `${entry.versions} version(s); version ${entry.activeVersionNo} is active`) : null,
    entry.hasExamples ? badge("examples", "amber", "The active version has examples") : null)));
};

function renderAudit() {
  const rows = view.audit.map(a => h("tr", {},
    h("td", { text: dateTime(a.at) }),
    h("td", { text: a.author }),
    h("td", { text: a.action.toLowerCase() }),
    h("td", { text: a.kind ? `${a.kind === "PROMPT" ? "prompt" : "card"} ${a.key}${a.versionId ? " (version id " + a.versionId + ")" : ""}` : "all" }),
    h("td", { text: a.reason ?? "" })));
  const clearLog = h("button", { type: "button", class: "button quiet", disabled: rows.length === 0,
    title: "Delete every entry of this log. The versions and the active choices stay as they are.",
    onclick: async () => {
      if (!window.confirm("Clear the audit log?\n\nEvery entry is deleted. The prompt and rule card versions stay as they are.")) return;
      try {
        const result = await api.clearInstructionAudit();
        notify(`Cleared ${number(result.cleared)} audit entries`, "success");
        view.audit = await api.instructionAudit();
        renderAudit();
      } catch (error) {
        notify(error.message);
      }
    } }, "Clear log");
  clear($("#instr-audit"), h("div", { class: "panel-heading" }, h("div", { class: "heading-with-action" }, h("h2", { text: "Audit log" }), clearLog)),
    rows.length ? h("div", { class: "table-wrap" }, h("table", { class: "instr-versions" },
      h("thead", {}, h("tr", {}, ["When", "Who", "What", "Item", "Why"].map(t => h("th", { text: t })))), h("tbody", {}, rows)))
      : h("div", { class: "empty-state", text: "Nothing recorded yet." }));
}
