// The editor of one prompt or rule card: its text, the reason for a change, its versions with changes, and activation.
import { api } from "./api.js";
import { badge, clear, dateTime, h, number } from "./dom.js";
import { lineDiff } from "./diff.js";
import { canonical, exampleEditor } from "./exampleform.js";
import { markdownView } from "./mdview.js";

// The name stays while the page is open, so it is typed once.
let author = "";

export function itemEditor({ kind, item, notify, reload }) {
  const isCard = kind === "cards";
  const active = item.active;
  let basis = active;

  const body = h("textarea", { class: "instr-text", rows: 16, spellcheck: "false", "aria-label": isCard ? "Rule card instructions" : "Prompt text",
    title: isCard ? "The text the model gets for this rule. Keep the line that starts with 'Purpose: ' and either the first bullet under RULE GUIDANCE or the checklist line that starts with '3. '."
      : "The system prompt of this pass. Only the text can be changed here; the answer format stays as it is." });
  body.value = active?.body ?? "";
  if (!active && item.versions.length) {
    // A draft waits for its text: show the newest version so it can be written.
    const latest = item.versions.reduce((a, b) => (b.versionNo > a.versionNo ? b : a));
    api.instructionVersion(latest.versionId).then(full => { body.value = full.body; basis = full; refresh(); }).catch(() => {});
  }
  const exBox = isCard ? h("div", { class: "ex-host" }, h("p", { class: "subtle", text: "Loading the example form…" })) : null;
  let exForm = null;
  if (isCard) {
    api.exampleTemplate(item.key).then(template => {
      exForm = exampleEditor({ ruleId: item.key, template, initial: active?.examples ?? "", onChange: () => refresh() });
      clear(exBox, exForm.element);
      refresh();
    }).catch(error => clear(exBox, h("p", { class: "stage-note", text: "The example form could not be built: " + error.message })));
  }
  const who = h("input", { type: "text", maxlength: 100, placeholder: "Your name", "aria-label": "Your name", title: "Recorded with every change and every activation" });
  who.value = author;
  const why = h("input", { type: "text", maxlength: 500, placeholder: "Why this change", "aria-label": "Reason", title: "Recorded with the change; no double quotes" });
  const count = h("small", { class: "subtle" });
  const diffBox = h("div", { class: "diff-box hidden" });
  const save = h("button", { type: "button", class: "button secondary", title: "Keep this text as a new version. It is not used until you activate it." }, "Save as new version");
  const saveActivate = h("button", { type: "button", class: "button primary", title: "Keep this text as a new version and make it the active one, after the check passes" }, "Save and activate");

  const differsFromActive = () => body.value.trim() !== (active?.body ?? "").trim()
    || (isCard && exForm !== null && exForm.value() !== canonical(active?.examples ?? ""));
  const refresh = () => {
    author = who.value;
    count.textContent = `${number(body.value.length)} characters` + (basis && basis !== active ? ` · showing version ${basis.versionNo}, which is not the active one` : "");
    const ready = who.value.trim() !== "" && why.value.trim() !== "";
    save.disabled = !(ready && differsFromActive());
    saveActivate.disabled = save.disabled;
  };
  for (const field of [body, who, why]) field.addEventListener("input", refresh);

  const submit = async activate => {
    try {
      const saved = await api.saveInstruction(kind, item.key, { author: who.value.trim(), reason: why.value.trim(), body: body.value, examples: exForm?.value() ?? "", activate });
      notify(activate ? "Saved and activated" : `Saved as version ${saved.versionNo ?? ""}`.trim(), "success");
      await reload(item.key);
    } catch (error) {
      notify(error.message);
    }
  };
  save.addEventListener("click", () => submit(false));
  saveActivate.addEventListener("click", () => submit(true));
  const loadBuiltIn = isCard ? null : h("button", { type: "button", class: "button quiet",
    title: "Put the program's current text of this prompt in the box above, without saving anything. Then add your name and a reason and save it as a new version.",
    onclick: async () => {
      try {
        const built = await api.builtInPrompt(item.key);
        body.value = built.text;
        basis = { versionNo: `${built.version} (built-in)` };
        refresh();
        notify(`The built-in ${built.version} text is in the box above. Add your name and a reason, then save it.`, "info");
      } catch (error) {
        notify(error.message);
      }
    } }, "Load the built-in text");

  const view = async version => {
    const full = await api.instructionVersion(version.versionId);
    basis = full.versionId === active?.versionId ? active : full;
    body.value = full.body;
    if (exForm) exForm.load(full.examples ?? "");
    refresh();
    if (!preview.classList.contains("hidden")) clear(preview, markdownView(body.value));
    (preview.classList.contains("hidden") ? body : preview).scrollIntoView({ behavior: "smooth", block: "center" });
    notify(`Version ${full.versionNo} is shown in the text box above${full === active || full.versionId === active?.versionId ? " (the active version)" : "; it is not the active one"}.`, "info");
  };
  const changes = async version => {
    const full = await api.instructionVersion(version.versionId);
    clear(diffBox);
    diffBox.classList.remove("hidden");
    const close = h("button", { type: "button", class: "button quiet", title: "Hide this comparison", onclick: () => diffBox.classList.add("hidden") }, "Close");
    if (full.versionId === active?.versionId) {
      diffBox.append(h("p", { class: "subtle", text: item.versions.length > 1 ? "This is the active version; pick another version to compare it with." : "This is the only version, so there is nothing to compare it with." }), close);
      diffBox.scrollIntoView({ behavior: "smooth", block: "nearest" });
      return;
    }
    diffBox.append(h("p", { class: "subtle", text: `Version ${full.versionNo} compared with the active version ${active?.versionNo ?? "—"}: red lines are only in the active one, green lines only in version ${full.versionNo}.` }),
      diffPre(active?.body ?? "", full.body));
    if (isCard && ((active?.examples ?? "") !== (full.examples ?? ""))) {
      diffBox.append(h("p", { class: "subtle", text: "Examples:" }), diffPre(active?.examples ?? "", full.examples ?? ""));
    }
    diffBox.append(close);
    diffBox.scrollIntoView({ behavior: "smooth", block: "nearest" });
  };
  const activate = async version => {
    try {
      await api.activateInstruction(version.versionId, { author: who.value.trim(), reason: why.value.trim() });
      notify(`Version ${version.versionNo} is now active`, "success");
      await reload(item.key);
    } catch (error) {
      notify(error.message);
    }
  };

  const preview = h("div", { class: "instr-preview hidden" });
  const toggle = h("button", { type: "button", class: "button quiet", title: "Switch between the editable text and a readable preview of it. The preview is only for reading; the model gets the text of the editor." }, "Show preview");
  toggle.addEventListener("click", () => {
    const showing = !preview.classList.contains("hidden");
    if (!showing) clear(preview, markdownView(body.value));
    preview.classList.toggle("hidden", showing);
    body.classList.toggle("hidden", !showing);
    toggle.textContent = showing ? "Show preview" : "Edit text";
  });

  const versionRows = item.versions.map(v => {
    const isActive = v.versionId === active?.versionId;
    const ready = () => who.value.trim() !== "" && why.value.trim() !== "";
    return h("tr", { class: isActive ? "instr-active-row" : "" },
      h("td", {}, `v${v.versionNo}`, " ", isActive ? badge("active", "green", "The model is given this version") : null),
      h("td", { text: dateTime(v.createdAt) }),
      h("td", { text: v.author }),
      h("td", { text: v.reason }),
      h("td", { text: number(v.chars) + (v.hasExamples ? " + examples" : "") }),
      h("td", { class: "instr-actions" },
        h("button", { type: "button", class: "button quiet", title: "Put this version's text in the boxes above, without changing anything", onclick: () => view(v).catch(e => notify(e.message)) }, "View"),
        h("button", { type: "button", class: "button quiet", title: "Show what differs between this version and the active one", onclick: () => changes(v).catch(e => notify(e.message)) }, "Changes"),
        isActive ? null : h("button", { type: "button", class: "button quiet", title: "Make this version the active one, after the check passes. Needs your name and a reason above.",
          onclick: () => (ready() ? activate(v) : notify("Fill in your name and the reason first", "info")) }, "Activate")));
  });

  const root = h("div", { class: "instr-editor" },
    h("p", { class: "subtle", text: isCard
      ? "Only the text below goes to the model for this rule. The card header is fixed."
      : `Used by ${item.usedBy}. The built-in version is ${item.builtInVersion}. Only the text can be changed here; the answer format (JSON schema) stays as it is.` }),
    active ? h("p", { class: "subtle", text: `Active: version ${active.versionNo}, saved by ${active.author} on ${dateTime(active.createdAt)} (${active.reason}); activated by ${active.activatedBy} on ${dateTime(active.activatedAt)}.` })
      : h("p", { class: "stage-note", text: isCard ? "No version is active yet, so this rule is left out of the rule cards the model gets. Replace the [TO WRITE] lines in the text below, then save and activate it." : "Nothing is active yet: import the prompts first." }),
    !isCard && item.activeIsBuiltIn === false ? h("p", { class: "stage-note", text: `The active version is not the program's current ${item.builtInVersion} text: it was copied from an older one, or edited. Runs use the active version. To use the current text, load it, add your name and a reason, and save and activate it.` }) : null,
    isCard && item.kb ? h("p", { class: "subtle", text: kbLine(item.kb) }) : null,
    isCard ? h("details", { class: "how" }, h("summary", { text: "Card header (fixed, never sent to the model)", title: "The identity and the reliability labels of the card; they are made from the rule catalog and the KB" }),
      markdownView(item.header)) : null,
    h("div", { class: "instr-label" }, h("span", {}, isCard ? "Rule Card Instructions (sent to the model)" : "Prompt text", " ", toggle), body, preview),
    count,
    isCard ? h("div", { class: "instr-label" }, "Examples (optional)",
      h("p", { class: "subtle", text: "Fill in what the table and the row look like, which cell each parameter of this rule points at, and why. They reach the model only when you tick this card's examples for a run." }), exBox) : null,
    h("div", { class: "instr-who" }, h("label", {}, "Your name", who), h("label", {}, "Reason", why)),
    h("div", { class: "action-cluster" }, loadBuiltIn, save, saveActivate),
    h("h4", { text: "Versions" }),
    h("div", { class: "table-wrap" }, h("table", { class: "instr-versions" },
      h("thead", {}, h("tr", {}, ["Version", "Saved", "By", "Reason", "Size", ""].map(t => h("th", { text: t })))),
      h("tbody", {}, versionRows))),
    diffBox);
  refresh();
  return root;
}

function kbLine(kb) {
  if (!kb.available) return "The KB cannot be read, so no rule counts are shown.";
  return `In the KB (${kb.buildId}): ${number(kb.instances)} rule instance(s) in ${number(kb.documents)} document(s).`;
}

function diffPre(before, after) {
  const lines = lineDiff(before, after);
  const rows = [];
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].type !== "same") {
      rows.push(h("span", { class: "diff-" + lines[i].type }, (lines[i].type === "add" ? "+ " : "- ") + lines[i].text));
      continue;
    }
    let end = i;
    while (end < lines.length && lines[end].type === "same") end++;
    // Three lines of context around a change; a longer stretch of equal lines is folded.
    const keepStart = i === 0 ? 0 : 3;
    const keepEnd = end === lines.length ? 0 : 3;
    if (end - i <= keepStart + keepEnd + 1) {
      for (let k = i; k < end; k++) rows.push(h("span", { class: "diff-same" }, "  " + lines[k].text));
    } else {
      for (let k = i; k < i + keepStart; k++) rows.push(h("span", { class: "diff-same" }, "  " + lines[k].text));
      rows.push(h("span", { class: "diff-same" }, `  … ${end - i - keepStart - keepEnd} unchanged lines …`));
      for (let k = end - keepEnd; k < end; k++) rows.push(h("span", { class: "diff-same" }, "  " + lines[k].text));
    }
    i = end - 1;
  }
  return h("pre", { class: "diff-pre" }, rows);
}
