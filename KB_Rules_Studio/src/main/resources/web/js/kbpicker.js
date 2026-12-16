// The "KB in use" dropdown: the start-up KB and the validated builds made here; a change switches the KB Assign rules reads.
import { clear, h } from "./dom.js";

const STARTUP = "";

export function renderKbPicker(app, el) {
  const { config, kbChoices, target } = app.state;
  if (!config) return;
  // A build that is the start-up file replaces the generic entry, so one database shows once.
  const startupBuild = (kbChoices ?? []).find((p) => p.startup);
  const current = config.kbSource === "pipeline" ? config.kbPipelineId : startupBuild?.pipelineId ?? STARTUP;
  const select = h("select", { "aria-label": "KB in use" });
  if (!startupBuild) select.append(h("option", { value: STARTUP, text: "Start-up KB" }));
  for (const p of kbChoices ?? []) {
    if (p.selectable || p.startup || p.pipelineId === current) select.append(h("option", { value: p.pipelineId, text: `${p.label} · ${p.pipelineId}` }));
  }
  select.value = current;
  const busy = Boolean(target?.busy);
  select.disabled = busy;
  select.title = busy ? "Rules are being assigned; wait for it before changing the KB" : "The KB database that Assign Rules reads. A change applies at once.";
  select.addEventListener("change", async () => {
    const wanted = select.value;
    try {
      await app.api.selectKb(wanted === STARTUP ? { startup: true } : { pipelineId: wanted });
      await app.reloadKb();
      document.dispatchEvent(new Event("kb-changed"));
      app.notify(wanted === STARTUP ? "Assign Rules reads the start-up KB again" : `Assign Rules now reads ${wanted}`, "success");
    } catch (error) {
      select.value = current;
      app.notify(error.message);
    }
  });
  clear(el, select, h("small", { class: "block", text: config.kbDb ?? "" }));
}
