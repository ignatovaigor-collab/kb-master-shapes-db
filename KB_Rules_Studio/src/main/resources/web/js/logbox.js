// A job log redrawn on every poll: it keeps where the reader scrolled, and follows the newest line only while they are at the end.
import { h } from "./dom.js";

const kept = new Map();

export function logBox(key, text) {
  const pre = h("pre", { class: "job-log", text });
  const before = kept.get(key);
  pre.addEventListener("scroll", () => kept.set(key, { top: pre.scrollTop, atEnd: pre.scrollHeight - pre.scrollTop - pre.clientHeight < 8 }));
  requestAnimationFrame(() => { pre.scrollTop = !before || before.atEnd ? pre.scrollHeight : before.top; });
  return pre;
}
