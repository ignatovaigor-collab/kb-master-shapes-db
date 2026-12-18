// The Studio's JSON API. Same-origin requests carry the Origin header the server requires for changing calls.

export class ApiError extends Error {
  constructor(message, status) {
    super(message);
    this.status = status;
  }
}

async function request(path, method = "GET", body) {
  const options = { method, headers: { Accept: "application/json" } };
  if (method !== "GET") {
    options.headers["Content-Type"] = "application/json";
    options.body = JSON.stringify(body ?? {});
  }
  const response = await fetch("/api/v1" + path, options).catch(() => {
    throw new ApiError("The Studio server did not answer. It may have been restarted; reload the page and try again.", 0);
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new ApiError(data.error || response.status + " " + response.statusText, response.status);
  return data;
}

const e = encodeURIComponent;
const target = (title, code) => `/titles/${e(title)}/targets/${e(code)}`;
const q = mode => (mode === "dynamic" ? "?mode=dynamic" : "");

export const api = {
  health: () => fetch("/health").then(r => r.json()),
  config: () => request("/config"),
  kbBuilds: () => request("/kb/builds"),
  kbPackages: () => request("/kb/packages"),
  addKbPackage: (name, sourcePath) => request("/kb/packages", "POST", { name, sourcePath }),
  removeKbPackage: name => request(`/kb/packages/${e(name)}`, "DELETE"),
  kbPipelines: () => request("/kb/pipelines").then(d => d.pipelines),
  kbPipeline: id => request(`/kb/pipelines/${e(id)}`),
  createKbPipeline: label => request("/kb/pipelines", "POST", { label: label ?? "" }),
  runKbPipeline: id => request(`/kb/pipelines/${e(id)}/run`, "POST"),
  approveKbPipeline: (id, body) => request(`/kb/pipelines/${e(id)}/approve`, "POST", body),
  publishKbPipeline: (id, body) => request(`/kb/pipelines/${e(id)}/publish`, "POST", body),
  kbReport: (id, key) => request(`/kb/pipelines/${e(id)}/reports/${e(key)}`),
  deleteKbPipeline: id => request(`/kb/pipelines/${e(id)}`, "DELETE"),
  selectKb: body => request("/kb/selection", "POST", body),
  titles: () => request("/titles").then(d => d.titles),
  title: id => request(`/titles/${e(id)}`),
  createTitle: (name, sourcePath) => request("/titles", "POST", { name, sourcePath }),
  prepareTitle: id => request(`/titles/${e(id)}/prepare`, "POST"),
  removeTitle: (id, confirm) => request(`/titles/${e(id)}`, "DELETE", { confirm }),
  targets: id => request(`/titles/${e(id)}/targets`).then(d => d.targets),
  resultsSummary: (id, mode = "dynamic") => request(`/titles/${e(id)}/results-summary` + q(mode)),
  target: (title, code) => request(target(title, code)),
  rankParents: (title, code, body) => request(target(title, code) + "/rank-parents", "POST", body),
  rankAll: (title, body) => request(`/titles/${e(title)}/rank-all`, "POST", body),
  assignAll: (title, replaceAssigned = false, mode = "dynamic", examples = [], offerGated = false, markupMedium = true) => request(`/titles/${e(title)}/assign-all`, "POST", { replaceAssigned, mode, examples, offerGated, markupMedium }),
  cleanup: confirm => request("/assignments/cleanup", "POST", { confirm }),
  parent: (title, code) => request(target(title, code) + "/parent"),
  decideParent: (title, code, body) => request(target(title, code) + "/parent", "POST", body),
  assign: (title, code, mode = "dynamic", examples = [], offerGated = false, markupMedium = true) => request(target(title, code) + "/assign", "POST", { mode, examples, offerGated, markupMedium }),
  result: (title, code, mode = "dynamic") => request(target(title, code) + "/result" + q(mode)),
  files: (title, code, mode = "dynamic") => request(target(title, code) + "/files" + q(mode)),
  progress: (title, code, mode = "dynamic") => request(target(title, code) + "/progress" + q(mode)),
  llmCalls: (title, code, mode = "dynamic") => request(target(title, code) + "/llm-calls" + q(mode)),
  llmCall: (title, code, pass, chunk, mode = "dynamic") => request(target(title, code) + `/llm-calls/${e(pass)}/${e(chunk)}` + q(mode)),
  llmSystemPrompt: (title, code, pass, mode = "dynamic") => request(target(title, code) + `/llm-calls/${e(pass)}/system-prompt` + q(mode)),
  openFolder: (title, code, what, mode = "dynamic") => request(target(title, code) + "/open-folder", "POST", { what, mode }),
  exportCms: (title, code, mode = "dynamic") => request(target(title, code) + "/export", "POST", { mode }),
  exportUrl: (title, code, mode = "dynamic") => "/api/v1" + target(title, code) + "/export/file" + q(mode),
  exportExists: async (title, code, mode = "dynamic") => (await fetch("/api/v1" + target(title, code) + "/export/file" + q(mode), { method: "HEAD" })).ok,
  job: id => request(`/jobs/${e(id)}`),
  jobs: () => request("/jobs?limit=20").then(d => d.jobs),
  jobLog: (id, after = 0) => request(`/jobs/${e(id)}/log?after=${after}&limit=200`).then(d => d.lines),
  cancelJob: id => request(`/jobs/${e(id)}/cancel`, "POST"),
  instructions: () => request("/instructions"),
  importInstructions: author => request("/instructions/import", "POST", { author }),
  checkInstructions: () => request("/instructions/check", "POST"),
  instructionItems: kind => request(`/instructions/${kind}`).then(d => d.items),
  instructionItem: (kind, key) => request(`/instructions/${kind}/${e(key)}`),
  missingInstructionCards: () => request("/instructions/cards/missing").then(d => d.items),
  exportCardsUrl: "/api/v1/instructions/cards/export",
  importCards: (author, file, apply, activateNew = false) => request("/instructions/cards/import", "POST", { author, file, apply, activateNew }),
  createCardDraft: (key, author) => request(`/instructions/cards/${e(key)}/draft`, "POST", { author }),
  builtInPrompt: key => request(`/instructions/prompts/${e(key)}/built-in`),
  instructionVersion: id => request(`/instructions/versions/${id}`),
  exampleTemplate: key => request(`/instructions/cards/${e(key)}/example-template`),
  previewExamples: (key, examples) => request(`/instructions/cards/${e(key)}/examples/preview`, "POST", { examples }),
  instructionSnapshot: id => request(`/instructions/snapshots/${id}`),
  saveInstruction: (kind, key, body) => request(`/instructions/${kind}/${e(key)}/versions`, "POST", body),
  activateInstruction: (id, body) => request(`/instructions/versions/${id}/activate`, "POST", body),
  clearInstructionAudit: () => request("/instructions/audit", "DELETE"),
  instructionAudit: (kind, key) => request("/instructions/audit?limit=100" + (kind ? `&kind=${kind}&key=${e(key)}` : "")).then(d => d.items)
};
