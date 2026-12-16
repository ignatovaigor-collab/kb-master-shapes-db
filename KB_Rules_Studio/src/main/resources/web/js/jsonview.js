// A collapsible JSON view built from DOM nodes (never markup), with find, copy and download. Large branches are drawn when opened.
import { h } from "./dom.js";

const LONG = 400;

/** value: any parsed JSON; name: the file name offered by Download; depth: how many levels start open. */
export function jsonViewer(value, { name = "data.json", depth = 2 } = {}) {
  const text = () => (typeof value === "string" ? value : JSON.stringify(value, null, 2));
  const tree = h("div", { class: "json-tree" }, node(null, value, 0, depth));
  const status = h("small", { class: "subtle json-status", "aria-live": "polite" });
  const find = h("input", { type: "search", class: "json-find", placeholder: "Find in this JSON", "aria-label": "Find in this JSON" });
  find.addEventListener("input", () => search(tree, find.value.trim(), status));
  return h("div", { class: "json-viewer" },
    h("div", { class: "json-tools" }, find, status,
      h("button", { type: "button", class: "button quiet small", onclick: () => setAll(tree, true) }, "Expand all"),
      h("button", { type: "button", class: "button quiet small", onclick: () => setAll(tree, false) }, "Collapse all"),
      copyButton(text), downloadButton(name, text)),
    tree);
}

export function copyButton(getText, label = "Copy") {
  const button = h("button", { type: "button", class: "button quiet small", title: "Copy to the clipboard" }, label);
  button.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(getText());
      button.textContent = "Copied";
    } catch {
      button.textContent = "Copy failed";
    }
    setTimeout(() => { button.textContent = label; }, 1500);
  });
  return button;
}

export function downloadButton(name, getText) {
  const button = h("button", { type: "button", class: "button quiet small", title: "Save as a file" }, "Download");
  button.addEventListener("click", () => {
    const url = URL.createObjectURL(new Blob([getText()], { type: "application/json" }));
    const link = h("a", { href: url, download: name });
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  });
  return button;
}

function node(key, value, level, openDepth) {
  const label = key === null ? [] : [h("span", { class: "json-key", text: key + ": " })];
  if (value !== null && typeof value === "object") {
    const array = Array.isArray(value);
    const entries = array ? value.map((v, i) => [String(i), v]) : Object.entries(value);
    if (entries.length === 0) return line(label, h("span", { class: "json-null", text: array ? "[]" : "{}" }));
    const children = h("div", { class: "json-children" });
    let drawn = false;
    const fill = () => {
      if (drawn) return;
      drawn = true;
      for (const [k, v] of entries) children.append(node(k, v, level + 1, openDepth));
    };
    const branch = h("details", { class: "json-branch" },
      h("summary", {}, ...label, h("span", { class: "json-hint", text: array ? `[${entries.length}]` : `{${entries.length}}` })), children);
    branch._fill = fill;
    branch.addEventListener("toggle", () => { if (branch.open) fill(); });
    if (level < openDepth) { branch.open = true; fill(); }
    return branch;
  }
  if (typeof value === "string") return line(label, stringNode(value));
  return line(label, h("span", { class: typeof value === "number" ? "json-num" : "json-lit", text: String(value) }));
}

function line(label, value) {
  return h("div", { class: "json-line" }, ...label, value);
}

function stringNode(value) {
  const span = h("span", { class: "json-str" });
  span._full = value;
  if (value.length <= LONG) {
    span.textContent = JSON.stringify(value);
    return span;
  }
  const more = h("button", { type: "button", class: "json-more" }, `show all ${value.length.toLocaleString()} characters`);
  span.textContent = JSON.stringify(value.slice(0, LONG)).slice(0, -1) + "… ";
  more.addEventListener("click", () => {
    span.textContent = JSON.stringify(value);
  });
  span.append(more);
  return span;
}

function setAll(tree, open) {
  let branches = [...tree.querySelectorAll("details")];
  while (branches.length) {
    for (const branch of branches) {
      if (open) branch._fill?.();
      branch.open = open;
    }
    branches = open ? [...tree.querySelectorAll("details")].filter(branch => !branch.open) : [];
  }
}

/** Marks the lines that hold the text and opens the branches to them; the first one is scrolled into view. */
function search(tree, query, status) {
  for (const hit of tree.querySelectorAll(".json-hit")) hit.classList.remove("json-hit");
  if (query.length < 2) { status.textContent = ""; return; }
  setAll(tree, true);
  const needle = query.toLowerCase();
  let count = 0;
  let first = null;
  for (const element of tree.querySelectorAll(".json-line, summary")) {
    const str = element.querySelector(".json-str");
    const own = (element.querySelector(".json-key")?.textContent ?? "") + (str ? str._full : element.querySelector(".json-num, .json-lit")?.textContent ?? "");
    if (own.toLowerCase().includes(needle)) {
      element.classList.add("json-hit");
      first ??= element;
      count++;
    }
  }
  status.textContent = count === 0 ? "No match" : `${count} match${count === 1 ? "" : "es"}`;
  first?.scrollIntoView({ block: "nearest" });
}
