// The Debug view of the model calls: what was sent and what came back for every packet of each pass, like a request log.
import { badge, clear, dateTime, h, number } from "./dom.js";
import { copyButton, jsonViewer } from "./jsonview.js";

const PASS_TITLE = { PLACEMENT: "Judge (pass 1)", EXTENSION: "Extend (pass 2)", SUGGESTION: "Suggest (pass 3)", MARKUP: "Markup (pass 4)" };
const PASS_URL = { PLACEMENT: "judge", EXTENSION: "extend", SUGGESTION: "suggest", MARKUP: "markup" };
const TONE = { OK: "green", DONE: "green", INVALID: "amber", EMPTY: "amber", SPLIT: "amber", HTTP_ERROR: "red", EXCEPTION: "red", FAILED: "red", RUNNING: "blue" };
const WORDS = { OK: "answered", DONE: "answered", INVALID: "answer rejected", EMPTY: "empty answer", SPLIT: "split in two", HTTP_ERROR: "service error",
  EXCEPTION: "no connection", FAILED: "failed", RUNNING: "in progress" };
const REFRESH_MS = 2500;
const TABS = [["overview", "Overview"], ["request", "Request"], ["response", "Response"], ["attempts", "Tries"]];

// The page is redrawn on every poll, so what is open and what was loaded lives here.
const openBoxes = new Set();
const bodies = new Map();
let cache = { key: null, data: null, at: 0, loading: false, error: null };
const prompts = new Map();
let view = null;
let opener = null;
let sequence = 0;
let listening = false;
let currentApp = null;

function context(app) {
  const { title, code, mode, progress } = app.state;
  return { title: title?.titleId, code, mode, runId: progress?.runId };
}

const keyOf = c => [c.title, c.code, c.mode, c.runId].join("|");

/** The collapsed "Debug" box of one model stage; stage is an entry of STAGES with a pass. */
export function debugBox(app, stage) {
  currentApp = app;
  const kind = stage.pass;
  const body = h("div", { class: "debug-body" });
  bodies.set(kind, { body, key: keyOf(context(app)) });
  const box = h("details", { class: "debug-box", open: openBoxes.has(kind), "aria-live": "off" },
    h("summary", { text: "Debug: what went to the model", title: "Every request sent to the model in this pass and every answer that came back, packet by packet" }), body);
  box.addEventListener("toggle", () => {
    if (box.open) { openBoxes.add(kind); refresh(app, true); } else openBoxes.delete(kind);
  });
  paint(kind);
  if (box.open) refresh(app, false);
  return box;
}

async function refresh(app, force) {
  const c = context(app);
  if (!c.title || !c.code || !c.runId) return;
  const key = keyOf(c);
  if (cache.key !== key) cache = { key, data: null, at: 0, loading: false, error: null };
  if (cache.loading || (!force && Date.now() - cache.at < REFRESH_MS)) return;
  cache.loading = true;
  try {
    const data = await app.api.llmCalls(c.title, c.code, c.mode);
    if (cache.key === key) { cache.data = data; cache.error = null; }
  } catch (error) {
    if (cache.key === key) cache.error = error.message;
  }
  if (cache.key === key) { cache.loading = false; cache.at = Date.now(); }
  for (const kind of bodies.keys()) paint(kind);
}

function paint(kind) {
  const entry = bodies.get(kind);
  if (!entry) return;
  const pass = entry.key === cache.key ? cache.data?.passes?.[kind] : null;
  clear(entry.body);
  if (entry.key !== cache.key || (!cache.data && !cache.error)) entry.body.append(h("p", { class: "subtle", text: "Loading…" }));
  else if (cache.error) entry.body.append(h("p", { class: "stage-note", text: cache.error }));
  else if (!pass) entry.body.append(h("p", { class: "subtle", text: "No model call has been recorded for this pass yet." }));
  else entry.body.append(...passView(kind, pass));
}

function passView(kind, pass) {
  const exact = pass.exact;
  const rows = [];
  for (const packet of pass.packets) {
    rows.push(packetRow(kind, packet));
    if (packet.attempts.length > 1) for (const attempt of packet.attempts) rows.push(tryRow(kind, packet, attempt));
  }
  return [
    h("p", { class: "debug-meta" },
      badge(exact ? "request recorded" : "reconstructed", exact ? "green" : "amber",
        exact ? "The request and every try were saved when the call was made" : "This run was made before call logging existed. The request is rebuilt from the saved packet; tries are not available."),
      ` ${pass.model ?? "model unknown"} · reasoning ${pass.effort ?? "n/a"} · prompt ${pass.promptVersion ?? "n/a"} `,
      h("button", { type: "button", class: "button quiet small", onclick: () => openPanel(kind, null, "request", null, true) }, "System prompt")),
    pass.packets.length === 0 ? h("p", { class: "subtle", text: "No packet has been sent yet." }) :
      h("table", { class: "debug-table" },
        h("thead", {}, h("tr", {}, ["Packet", "Result", "Tries", "Items", "Tokens in / out", "Time", ""].map(t => h("th", { scope: "col", text: t })))),
        h("tbody", {}, rows))
  ];
}

function seconds(ms) {
  return ms ? (ms / 1000).toFixed(1) + " s" : "";
}

function packetRow(kind, packet) {
  const result = packet.status;
  return h("tr", { class: packet.parent ? "debug-child" : "" },
    h("td", { text: (packet.parent ? "↳ " : "") + packet.chunk }),
    h("td", {}, badge(WORDS[result] ?? result, TONE[result] ?? "neutral", packet.error || undefined)),
    h("td", { text: String(packet.attempts.length || packet.tries || "") }),
    h("td", { text: packet.items ? number(packet.items) : "" }),
    h("td", { text: packet.promptTokens || packet.completionTokens ? `${number(packet.promptTokens)} / ${number(packet.completionTokens)}` : "" }),
    h("td", { text: seconds(packet.latencyMs) }),
    h("td", { class: "debug-actions" },
      h("button", { type: "button", class: "button quiet small", onclick: () => openPanel(kind, packet.chunk, "request") }, "Request"),
      h("button", { type: "button", class: "button quiet small", onclick: () => openPanel(kind, packet.chunk, "response") }, "Response")));
}

function tryRow(kind, packet, attempt) {
  return h("tr", { class: "debug-try" },
    h("td", { text: `try ${attempt.tryNo}` }),
    h("td", {}, badge(WORDS[attempt.outcome] ?? attempt.outcome, TONE[attempt.outcome] ?? "neutral", attempt.error || undefined)),
    h("td", { text: attempt.httpStatus ? "HTTP " + attempt.httpStatus : "" }),
    h("td", {}),
    h("td", { text: attempt.promptTokens || attempt.completionTokens ? `${number(attempt.promptTokens)} / ${number(attempt.completionTokens)}` : "" }),
    h("td", { text: seconds(attempt.latencyMs) }),
    h("td", { class: "debug-actions" },
      h("button", { type: "button", class: "button quiet small", onclick: () => openPanel(kind, packet.chunk, "attempts", attempt.tryNo) }, "Response")));
}

// ---- the side panel ----

const panelEl = () => document.getElementById("debug-panel");

/** Opens the side panel on a packet (or, with system true, on the pass's system prompt). */
function openPanel(kind, chunk, tab, attemptNo = null, system = false) {
  const el = panelEl();
  if (!el) return;
  if (el.classList.contains("hidden")) opener = document.activeElement;
  view = { kind, chunk, tab, attemptNo, system, ctx: context(currentApp), detail: null, error: null };
  el.classList.remove("hidden");
  if (!listening) {
    listening = true;
    document.addEventListener("keydown", event => { if (event.key === "Escape" && !panelEl().classList.contains("hidden")) closePanel(); });
  }
  if (system) { paintPanel(); el.querySelector("[data-focus]")?.focus(); return; }
  load();
}

function closePanel() {
  panelEl().classList.add("hidden");
  clear(panelEl());
  view = null;
  opener?.focus?.();
}

async function load() {
  const mine = ++sequence;
  const { kind, chunk, ctx } = view;
  view.detail = null;
  view.error = null;
  paintPanel();
  panelEl().querySelector("[data-focus]")?.focus();
  try {
    const detail = await currentApp.api.llmCall(ctx.title, ctx.code, PASS_URL[kind], chunk, ctx.mode);
    if (mine === sequence && view) view.detail = detail;
  } catch (error) {
    if (mine === sequence && view) view.error = error.message;
  }
  if (mine === sequence && view) paintPanel();
}

function neighbours() {
  const packets = cache.data?.passes?.[view.kind]?.packets ?? [];
  const i = packets.findIndex(p => p.chunk === view.chunk);
  return { prev: i > 0 ? packets[i - 1].chunk : null, next: i >= 0 && i < packets.length - 1 ? packets[i + 1].chunk : null };
}

function go(chunk) {
  if (chunk) openPanel(view.kind, chunk, view.tab);
}

function paintPanel() {
  const el = panelEl();
  if (!view) return;
  const { prev, next } = view.system ? { prev: null, next: null } : neighbours();
  const heading = h("h2", { tabindex: "-1", "data-focus": "true", text: view.system ? `System prompt · ${PASS_TITLE[view.kind]}` : `Model call · ${PASS_TITLE[view.kind]} · packet ${view.chunk}` });
  const tabs = h("div", { class: "debug-tabs", role: "tablist" }, view.system ? null : TABS.map(([id, name]) =>
    h("button", { type: "button", role: "tab", "aria-selected": String(view.tab === id), class: "debug-tab" + (view.tab === id ? " active" : ""), onclick: () => { view.tab = id; paintPanel(); panelEl().querySelector(".debug-tab.active")?.focus(); } }, name)));
  clear(el,
    h("div", { class: "debug-head" }, heading,
      h("div", { class: "debug-nav" },
        view.system ? null : [
          h("button", { type: "button", class: "button quiet small", disabled: !prev, onclick: () => go(prev) }, "◀ Previous call"),
          h("button", { type: "button", class: "button quiet small", disabled: !next, onclick: () => go(next) }, "Next call ▶")],
        h("button", { type: "button", class: "button secondary small", onclick: closePanel, "aria-label": "Close the panel (Esc)" }, "Close"))),
    tabs,
    h("div", { class: "debug-content" }, content()));
}

function content() {
  if (view.system) return systemBody({ kind: view.kind, exactKnown: false });
  if (view.error) return h("p", { class: "stage-note", text: view.error });
  if (!view.detail) return h("p", { class: "subtle", text: "Loading…" });
  const d = view.detail;
  const parts = [d.exact ? null : h("p", { class: "stage-note", text: "This run was made before call logging existed. The request is rebuilt from the saved packet, and the system prompt may differ from the one used. Tries are not available; only the final answer was kept." })];
  parts.push({ overview, request, response, attempts }[view.tab](d));
  return parts;
}

function fact(name, value) {
  return value === null || value === undefined || value === "" ? [] : [h("dt", { text: name }), h("dd", {}, value)];
}

function overview(d) {
  const tries = d.attempts.length || d.final?.tries || 0;
  const last = d.attempts.at(-1);
  const spent = d.attempts.length ? d.attempts.reduce((sum, a) => sum + (a.latencyMs || 0), 0) : d.final?.latencyMs;
  const status = d.final?.status ?? last?.outcome ?? "RUNNING";
  return h("dl", { class: "debug-facts" },
    fact("Pass", PASS_TITLE[d.pass]), fact("Document", d.documentCode), fact("Packet", d.chunk),
    fact("Result", badge(WORDS[status] ?? status, TONE[status] ?? "neutral")),
    fact("Model", d.model), fact("Reasoning effort", d.effort), fact("Prompt version", d.promptVersion),
    fact("Started", d.attempts[0]?.startedAt ? dateTime(d.attempts[0].startedAt) : null),
    fact("Duration", seconds(spent)), fact("Tries", tries ? String(tries) : null),
    fact("Tokens in", number(last?.promptTokens ?? d.final?.promptTokens)), fact("Tokens out", number(last?.completionTokens ?? d.final?.completionTokens)),
    fact("Reasoning tokens", number(last?.reasoningTokens ?? d.final?.reasoningTokens)),
    fact("Request id", last?.requestId ?? d.final?.requestId), fact("HTTP status", String(last?.httpStatus ?? d.final?.httpStatus ?? "") || null),
    fact("Finish reason", last?.finishReason ?? d.final?.finishReason), fact("Error", d.final?.error ?? last?.error));
}

function request(d) {
  const r = d.request;
  const asSent = () => r.userMessagePrefix + JSON.stringify(r.packet);
  return h("div", {},
    h("h3", { text: "Settings" }),
    h("p", { class: "subtle", text: "The key and the endpoint are never saved or shown." }),
    jsonViewer(r.params, { name: "settings.json", depth: 1 }),
    h("details", { class: "debug-section" }, h("summary", { text: "System message" }), systemBody({ kind: d.pass, exactKnown: true })),
    h("h3", { text: "User message" }),
    h("pre", { class: "debug-pre", text: r.userMessagePrefix }),
    r.packet === null || r.packet === undefined ? h("p", { class: "subtle", text: "The packet was not kept." }) :
      [h("p", { class: "subtle", text: "The packet: each top-level entry below is one section of it (this document's tables, the KB source's tables, comments, rule definitions, items)." }),
        jsonViewer(r.packet, { name: `${d.chunk}-packet.json`, depth: 1 }),
        h("details", { class: "debug-section" }, h("summary", { text: "The user message as one text" }), copyButton(asSent), h("pre", { class: "debug-pre", text: asSent() }))],
    r.schema ? h("details", { class: "debug-section" }, h("summary", { text: `Required answer format (${r.schemaName})` }), jsonViewer(r.schema, { name: "schema.json", depth: 1 })) : null);
}

/** The system prompt of the pass, fetched when the section is first shown. */
function systemBody({ kind }) {
  const box = h("div", {}, h("p", { class: "subtle", text: "Loading…" }));
  const key = cache.key + "|" + kind;
  const show = data => {
    clear(box, data.exact === false ? h("p", { class: "stage-note", text: data.text ? "Rebuilt from the saved prompt of that version; the original request was not saved." : "The prompt of that run cannot be rebuilt (its version is no longer available)." }) : null,
      data.text ? [copyButton(() => data.text), h("pre", { class: "debug-pre", text: data.text }), h("small", { class: "subtle", text: `${number(data.text.length)} characters` })] : null);
  };
  if (prompts.has(key)) { show(prompts.get(key)); return box; }
  const ctx = view.ctx;
  currentApp.api.llmSystemPrompt(ctx.title, ctx.code, PASS_URL[kind], ctx.mode)
    .then(data => { prompts.set(key, data); show(data); })
    .catch(error => clear(box, h("p", { class: "stage-note", text: error.message })));
  return box;
}

function answerOf(response) {
  const text = response?.choices?.[0]?.message?.content;
  if (typeof text !== "string") return null;
  try { return JSON.parse(text); } catch { return text; }
}

function response(d) {
  const last = d.attempts.at(-1);
  const body = last ? last.response : d.final?.response;
  const answer = answerOf(body);
  const failed = last && last.outcome !== "OK";
  return h("div", {},
    failed ? h("p", { class: "stage-note", text: `This is the answer of the last try, which was not accepted (${WORDS[last.outcome] ?? last.outcome}${last.error ? ": " + last.error : ""}).` }) : null,
    body === null || body === undefined ? h("p", { class: "subtle", text: "No answer came back" + (d.final?.error ? ": " + d.final.error : ".") }) : [
      answer !== null ? [h("h3", { text: "The model's answer (parsed)" }), jsonViewer(answer, { name: `${d.chunk}-answer.json`, depth: 2 })] : null,
      h("details", { class: "debug-section", open: answer === null }, h("summary", { text: "Full response from the service" }), jsonViewer(body, { name: `${d.chunk}-response.json`, depth: 1 }))]);
}

function attempts(d) {
  if (d.attempts.length === 0) return h("p", { class: "subtle", text: "No tries were recorded for this packet." });
  const wanted = view.attemptNo ?? d.attempts.at(-1).tryNo;
  return h("div", {}, d.attempts.map(a => {
    const answer = answerOf(a.response);
    return h("details", { class: "debug-section", open: a.tryNo === wanted },
      h("summary", {}, `Try ${a.tryNo} `, badge(WORDS[a.outcome] ?? a.outcome, TONE[a.outcome] ?? "neutral"),
        ` ${a.httpStatus ? "HTTP " + a.httpStatus + " · " : ""}${seconds(a.latencyMs)} · ${number(a.promptTokens)} in / ${number(a.completionTokens)} out`),
      a.error ? h("p", { class: "stage-note", text: a.error }) : null,
      Array.isArray(a.validationErrors) && a.validationErrors.length ? h("ul", {}, a.validationErrors.map(e => h("li", { text: e }))) : null,
      a.response === null || a.response === undefined ? h("p", { class: "subtle", text: "No answer came back." }) : [
        answer !== null ? jsonViewer(answer, { name: `${d.chunk}-try${a.tryNo}-answer.json`, depth: 2 }) : null,
        h("details", { class: "debug-section" }, h("summary", { text: "Full response from the service" }), jsonViewer(a.response, { name: `${d.chunk}-try${a.tryNo}.json`, depth: 1 }))]);
  }));
}
