// A run always uses the active prompts and rule cards of Manage Instructions; its result is kept in the document's "dynamic" record.

/** Whether the document has a finished result. */
export const hasResult = target => target?.dynamic?.state === "ASSIGNED";

/** The id of the latest run, or null. */
export const runOf = target => target?.dynamic?.runId ?? null;
