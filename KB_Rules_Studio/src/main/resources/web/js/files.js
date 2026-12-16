// A line that says where a result file is on disk, with a button that shows it in the file manager.
import { h } from "./dom.js";

/** kind is "result" or "export"; the server answers with the paths, and the button sends only the kind back. */
export function fileLocation(app, kind, label) {
  const { title, target, mode } = app.state;
  const line = h("div", { class: "file-location", text: "Looking for the file…" });
  app.api.files(title.titleId, target.code, mode).then(files => {
    const info = files[kind];
    if (!info) return line.remove();
    const open = h("button", { type: "button", class: "button quiet",
      title: "Show it in the file manager of the computer the Studio runs on",
      onclick: () => app.api.openFolder(title.titleId, target.code, kind, mode).catch(error => app.notify(error.message)) }, "Open folder");
    line.replaceChildren(
      h("span", { class: "subtle", text: `${label}${info.exists ? "" : " (not created yet)"}:` }),
      h("code", { text: info.path, title: info.path }), open);
  }).catch(() => line.remove());
  return line;
}
