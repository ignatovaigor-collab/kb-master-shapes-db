// Shows a small subset of Markdown (headings, bullets, tables, **bold**, `code`) as elements; text never becomes markup.
import { h } from "./dom.js";

const inline = text => text.split(/(\*\*[^*]+\*\*|`[^`]+`)/).filter(Boolean).map(part =>
  part.startsWith("**") ? h("strong", { text: part.slice(2, -2) }) : part.startsWith("`") ? h("code", { text: part.slice(1, -1) }) : part);

const cells = line => line.trim().replace(/^\||\|$/g, "").split("|").map(c => c.trim());
const isRule = line => /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$/.test(line);

export function markdownView(text) {
  const lines = text.split("\n");
  const out = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (line.trim() === "") continue;
    if (line.trim().startsWith("```")) {
      const code = [];
      i++;
      while (i < lines.length && !lines[i].trim().startsWith("```")) code.push(lines[i++]);
      out.push(h("pre", { class: "md-code", text: code.join("\n") }));
    } else if (/^\s*-{3,}\s*$/.test(line)) {
      out.push(h("hr"));
    } else if (line.trim().startsWith("|")) {
      const rows = [];
      while (i < lines.length && lines[i].trim().startsWith("|")) rows.push(lines[i++]);
      i--;
      const head = cells(rows[0]);
      const body = rows.slice(1).filter(r => !isRule(r)).map(cells);
      out.push(h("div", { class: "table-wrap" }, h("table", { class: "md-table" },
        h("thead", {}, h("tr", {}, head.map(c => h("th", {}, inline(c))))),
        h("tbody", {}, body.map(r => h("tr", {}, r.map(c => h("td", {}, inline(c)))))))));
    } else if (/^#{1,6}\s/.test(line)) {
      out.push(h("h5", { class: "md-heading" }, inline(line.replace(/^#+\s*/, ""))));
    } else if (/^\s*[-*]\s/.test(line)) {
      const items = [];
      while (i < lines.length && /^\s*[-*]\s/.test(lines[i])) items.push(lines[i++].replace(/^\s*[-*]\s+/, ""));
      i--;
      out.push(h("ul", { class: "md-list" }, items.map(t => h("li", {}, inline(t)))));
    } else if (/^\s*\d+\.\s/.test(line)) {
      const items = [];
      while (i < lines.length && /^\s*\d+\.\s/.test(lines[i])) items.push(lines[i++].replace(/^\s*\d+\.\s+/, ""));
      i--;
      out.push(h("ol", { class: "md-list" }, items.map(t => h("li", {}, inline(t)))));
    } else {
      out.push(h("p", { class: "md-text" }, inline(line)));
    }
  }
  return h("div", { class: "md-view" }, out);
}
