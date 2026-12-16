// Tooltip texts for the chips (stages, states, statuses) that appear on more than one screen.

export const STAGE_TIP = {
  NEW: "Not ranked yet: no KB source has been looked up for this document.",
  PARENT_RANKED: "The KB documents are ranked. The top one is only recommended until someone confirms a source.",
  PARENT_CONFIRMED: "A KB source is confirmed, so rules can be assigned.",
  NO_VALID_PARENT: "An analyst decided the KB has no valid source for this document, so rules cannot be assigned.",
  ASSIGNING: "Rules are being assigned to this document right now.",
  ASSIGNED: "Rules are assigned. Review the result, then download the file for the CMS.",
  FAILED: "The last action failed. The message under it says why."
};

export const JOB_TIP = {
  queued: "Waiting for a free worker.",
  running: "The job is running. You can leave the page; it keeps going.",
  done: "The job finished.",
  failed: "The job stopped with an error. The log shows why.",
  cancelled: "The job was cancelled before it finished.",
  starting: "The job is being started."
};

export const BUILD_STATE_TIP = {
  RUNNING: "A step of this build is running.",
  FAILED: "A step failed. Open the build to see which one and why.",
  NEW: "Created, not started yet.",
  VALIDATED: "Built and validated. It needs a reviewer's approval before it can be published.",
  READY: "Approved and checked. It can be published now.",
  PUBLISHED: "Published: the build is active in its own database."
};

export const TITLE_STATUS_TIP = {
  READY: "The package was copied and processed; its documents can be opened.",
  FAILED: "The preparation failed. The message says why; Prepare again tries once more.",
  PREPARING: "The package is being copied and processed."
};

export const MODE_TIP = {
  RECOMMENDED: "The top-ranked KB source is only recommended. Nobody has confirmed it.",
  CONFIRMED: "An analyst (or the trust option) confirmed the KB source.",
  NO_VALID_PARENT: "An analyst declared that the KB has no valid source for this document."
};
