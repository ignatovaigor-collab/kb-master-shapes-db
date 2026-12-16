// A running background job: its message, a progress bar, the tail of its log and a cancel button.
import { badge, h } from "./dom.js";
import { logBox } from "./logbox.js";
import { JOB_TIP } from "./tips.js";

const TAIL = 30;

/** The job and its log default to the Assign workspace's; the Knowledge Base workspace passes its own. */
export function jobView(app, title, job = app.state.job, jobLog = app.state.jobLog) {
  const total = job?.progressTotal ?? 0;
  const fill = h("i");
  const bar = h("div", { class: "progress" + (total ? "" : " indeterminate"), role: "progressbar" }, fill);
  fill.style.width = total ? Math.round(100 * (job.progressDone / total)) + "%" : "";
  return h("div", { class: "job-view", "aria-live": "polite" },
    h("p", {}, h("strong", { text: title }), " ", badge(job ? job.status.toLowerCase() : "starting", "blue", JOB_TIP[job ? job.status.toLowerCase() : "starting"]),
      total ? h("span", { class: "subtle", text: ` step ${Math.min(job.progressDone + 1, total)} of ${total}` }) : null),
    job?.message ? h("p", { class: "subtle", text: job.message }) : null,
    bar,
    logBox("job", jobLog.slice(-TAIL).map(l => l.line).join("\n") || "Waiting for output…"),
    job ? h("button", { type: "button", class: "button quiet", title: "Ask the job to stop at its next check. Work already done is kept.", onclick: () => cancel(app, job.jobId) }, "Cancel") : null);
}

export async function cancel(app, jobId) {
  try {
    await app.api.cancelJob(jobId);
    app.notify("Cancel requested. The job stops at its next check.", "info");
  } catch (error) {
    app.notify(error.message);
  }
}
