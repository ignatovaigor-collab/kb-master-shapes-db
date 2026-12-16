// Small DOM helpers. Text only goes in through textContent or text nodes, never as markup, so server text cannot inject HTML.

export const $ = (selector, root = document) => root.querySelector(selector);

/** h("div", {class: "x", onclick: fn, dataset: {a: 1}}, "text", child, [more]) builds an element. */
export function h(tag, attrs = {}, ...children) {
  const element = document.createElement(tag);
  for (const [name, value] of Object.entries(attrs || {})) {
    if (value === null || value === undefined || value === false) continue;
    if (name === "class") element.className = value;
    else if (name === "text") element.textContent = value;
    else if (name === "dataset") Object.assign(element.dataset, value);
    else if (name.startsWith("on") && typeof value === "function") element.addEventListener(name.slice(2), value);
    else if (value === true) element.setAttribute(name, "");
    else element.setAttribute(name, String(value));
  }
  append(element, children);
  return element;
}

function append(parent, children) {
  for (const child of children.flat(Infinity)) {
    if (child === null || child === undefined || child === false) continue;
    parent.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
}

export function clear(element, ...children) {
  element.replaceChildren();
  append(element, children);
  return element;
}

export const badge = (text, tone = "neutral", title) => h("span", { class: "badge badge-" + tone, title }, text);

export const number = value => new Intl.NumberFormat().format(value ?? 0);
export const percent = value => (100 * (value || 0)).toFixed(1) + "%";

export function dateTime(iso) {
  if (!iso) return "";
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

/** "T2 R5 C3" for one placement; missing parts are left out. */
export function place(p) {
  return ["T" + p.T, p.R == null ? null : "R" + p.R, p.C == null ? null : "C" + p.C].filter(Boolean).join(" ");
}
