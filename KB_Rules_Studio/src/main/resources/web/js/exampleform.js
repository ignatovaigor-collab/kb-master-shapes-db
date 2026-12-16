// The examples of one rule card as a form built from the rule's own parameters; the server checks them and shows what the model gets.
import { api } from "./api.js";
import { clear, h } from "./dom.js";

const PREVIEW_DELAY = 400;
const VERDICT_TEXT = { ASSIGN: "Assign: the rule belongs here", REJECT: "Reject: the rule does not belong here" };

export const isStructured = text => typeof text === "string" && text.trimStart().startsWith("{");

function parse(text) {
  try {
    const json = JSON.parse(text);
    return Array.isArray(json.examples) ? json.examples : [];
  } catch {
    return [];
  }
}

const used = p => {
  const out = { cellRole: p.cellRole };
  if (p.control) out.control = p.control;
  if (p.note) out.note = p.note;
  return out;
};

function model(examples) {
  return examples.map(e => ({
    verdict: e.verdict,
    tableHeader: e.tableHeader ?? "",
    rowLabel: e.rowLabel ?? "",
    parameters: Object.fromEntries(Object.entries(e.parameters ?? {}).filter(([, p]) => p.cellRole).sort(([a], [b]) => (a < b ? -1 : 1)).map(([n, p]) => [n, used(p)])),
    signals: [...(e.signals ?? [])].sort(),
    why: e.why ?? ""
  }));
}

/** The examples text to save, or "" for none; equal content always gives equal text. */
const serialize = examples => (examples.length === 0 ? "" : JSON.stringify({ format: "examples-v1", examples: model(examples) }));

/** What a stored examples text looks like once the form has read it, for telling whether the form changed it. */
export const canonical = text => (isStructured(text) ? serialize(parse(text)) : (text ?? "").trim());

/** The form: {element, value(), load(text)}; onChange runs after every edit. */
export function exampleEditor({ ruleId, template, initial, onChange }) {
  const { choices, parameters, hints } = template;
  let examples = [];
  let legacy = null;
  const root = h("div", { class: "ex-form" });
  const preview = h("div", { class: "ex-preview" });
  let timer = null;

  const blank = () => ({ verdict: "ASSIGN", tableHeader: "", rowLabel: "", parameters: {}, signals: [], why: "" });
  const load = text => {
    legacy = null;
    examples = [];
    if (isStructured(text)) examples = parse(text).map(e => ({ verdict: e.verdict ?? "ASSIGN", tableHeader: e.tableHeader ?? "", rowLabel: e.rowLabel ?? "",
      parameters: { ...(e.parameters ?? {}) }, signals: [...(e.signals ?? [])], why: e.why ?? "" }));
    else if (text && text.trim()) legacy = text;
    draw();
  };

  const changed = () => {
    onChange();
    clearTimeout(timer);
    timer = setTimeout(refreshPreview, PREVIEW_DELAY);
  };

  async function refreshPreview() {
    if (legacy !== null) { clear(preview); return; }
    if (examples.length === 0) {
      clear(preview, h("p", { class: "subtle", text: "No examples: this card is sent to the model without any." }));
      return;
    }
    try {
      const result = await api.previewExamples(ruleId, JSON.parse(serialize(examples)));
      clear(preview, result.ok
        ? [h("p", { class: "subtle", text: "This is the text the model gets (checked):" }), h("pre", { class: "debug-pre", text: result.text })]
        : h("p", { class: "stage-note", text: "To fix before saving: " + result.problem }));
    } catch (error) {
      clear(preview, h("p", { class: "stage-note", text: error.message }));
    }
  }

  function field(label, tip, input) {
    return h("label", { class: "ex-field", title: tip }, h("span", { text: label }), input);
  }

  function textInput(value, max, set, placeholder) {
    const input = h("input", { type: "text", maxlength: max, placeholder, value });
    input.addEventListener("input", () => { set(input.value); changed(); });
    return input;
  }

  function roleSelect(current, set) {
    const select = h("select", { "aria-label": "Cell role" }, h("option", { value: "", text: "not used" }), choices.cellRoles.map(r => h("option", { value: r, text: r })));
    select.value = current ?? "";
    select.addEventListener("change", () => { set(select.value); changed(); });
    return select;
  }

  function parameterTable(example) {
    const rows = parameters.map(p => {
      const state = (example.parameters[p.name] ??= { cellRole: "", control: "", note: "" });
      const tip = [p.instruction, `Group ${p.group}${p.groupRequired ? " (required)" : " (optional)"}`, (p.types ?? []).join(", "), p.nullable ? "can be empty" : "cannot be empty"].filter(Boolean).join("\n");
      return h("tr", {},
        h("td", { title: tip }, h("strong", { text: p.name }), " ", h("small", { class: "subtle", text: `${p.group}${p.nullable ? ", optional" : ""}` })),
        h("td", {}, roleSelect(state.cellRole, v => { state.cellRole = v; })),
        h("td", {}, textInput(state.control ?? "", 30, v => { state.control = v.trim(); }, "date, text…")),
        h("td", {}, textInput(state.note ?? "", choices.maxNote, v => { state.note = v; }, "optional, short")));
    });
    return h("table", { class: "ex-params" },
      h("thead", {}, h("tr", {}, ["Rule parameter", "Which cell", "Control type", "Short note"].map(t => h("th", { scope: "col", text: t })))),
      h("tbody", {}, rows));
  }

  function signalBoxes(example) {
    return h("div", { class: "ex-signals" }, choices.signals.map(name => {
      const input = h("input", { type: "checkbox", checked: example.signals.includes(name) });
      input.addEventListener("change", () => {
        if (input.checked && example.signals.length >= choices.maxSignals) { input.checked = false; return; }
        example.signals = input.checked ? [...example.signals, name] : example.signals.filter(s => s !== name);
        changed();
      });
      return h("label", { class: "example-choice" }, input, ` ${name}`);
    }));
  }

  function exampleBox(example, i) {
    const verdict = h("select", { "aria-label": "Verdict" }, choices.verdicts.map(v => h("option", { value: v, text: VERDICT_TEXT[v] ?? v })));
    verdict.value = example.verdict;
    verdict.addEventListener("change", () => { example.verdict = verdict.value; changed(); });
    return h("fieldset", { class: "ex-box" },
      h("legend", { text: `Example ${i + 1}` }),
      field("Result", "Whether the rule belongs on this row (Assign) or is a case where it must not be placed (Reject)", verdict),
      field("Table header", "The header row of the table, in the document's own words, cells separated by |", textInput(example.tableHeader, choices.maxLine, v => { example.tableHeader = v; }, "for example: REPORT DATE: | …")),
      field("Row", "The text of the row's label cell, in the document's own words", textInput(example.rowLabel, choices.maxLine, v => { example.rowLabel = v; }, "for example: DATE OF ASSEMBLY OF THE ENGAGEMENT FILE:")),
      parameterTable(example),
      h("p", { class: "subtle", text: "What decides it (at most " + choices.maxSignals + "):" }),
      signalBoxes(example),
      field("Why (one sentence)", "The reason a person would give; no line breaks", textInput(example.why, choices.maxLine, v => { example.why = v; }, "short and concrete")),
      h("button", { type: "button", class: "button quiet small", title: "Remove this example", onclick: () => { examples.splice(i, 1); draw(); changed(); } }, "Remove this example"));
  }

  function draw() {
    const add = h("button", { type: "button", class: "button secondary small", disabled: legacy !== null || examples.length >= choices.maxExamples,
      title: `Add one more example (at most ${choices.maxExamples})`, onclick: () => { examples.push(blank()); draw(); changed(); } }, "Add an example");
    clear(root,
      hints.length ? h("details", { class: "how" }, h("summary", { text: "What this rule is about (from its card)" }), hints.map(t => h("p", { text: t }))) : null,
      legacy !== null ? h("div", { class: "notice info-notice" },
        h("p", { text: "These examples were written as free text. They are sent as they are. Replace them with structured examples to use the form." }),
        h("pre", { class: "debug-pre", text: legacy }),
        h("button", { type: "button", class: "button secondary small", onclick: () => { legacy = null; examples = []; draw(); changed(); } }, "Replace with structured examples")) : null,
      examples.map(exampleBox), add, preview);
    refreshPreview();
  }

  load(initial);
  return { element: root, value: () => (legacy !== null ? legacy.trim() : serialize(examples)), load: text => { load(text); onChange(); } };
}
