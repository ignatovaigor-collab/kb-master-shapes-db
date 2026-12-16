// "I trust the system": ranking also confirms the top source, under the name given in a pop-up. Kept per browser tab.
import { $, h } from "./dom.js";

const KEY = "studio.trust";

export const trustedBy = () => sessionStorage.getItem(KEY);

/** The body part for a ranking call: {trust, analyst} while the box is checked, else nothing. */
export const trustBody = () => (trustedBy() ? { trust: true, analyst: trustedBy() } : {});

function askName() {
  const dialog = $("#trust-dialog");
  const input = $("#trust-name");
  input.value = localStorage.getItem("studio.analyst") ?? "";
  dialog.returnValue = "";
  return new Promise(resolve => {
    dialog.addEventListener("close", () => {
      const name = input.value.trim();
      if (dialog.returnValue === "ok" && name) localStorage.setItem("studio.analyst", name);
      resolve(dialog.returnValue === "ok" && name ? name : null);
    }, { once: true });
    dialog.showModal();
    input.focus();
  });
}

/** The check box; `rerender` runs after it changes so the buttons next to it show the right label. */
export function trustControl(rerender) {
  const box = h("input", { type: "checkbox", checked: Boolean(trustedBy()) });
  box.addEventListener("change", async () => {
    if (box.checked) {
      const name = await askName();
      if (name) sessionStorage.setItem(KEY, name);
      else box.checked = false;
    } else {
      sessionStorage.removeItem(KEY);
    }
    rerender();
  });
  return h("label", { class: "trust-box", title: "While checked, ranking also confirms the top-ranked KB source automatically under your name, without a manual review. Use it only if you accept the ranking as it is." }, box, h("span", {},
    h("strong", { text: "I trust the system" }),
    h("small", { text: trustedBy() ? `The top-ranked source is confirmed automatically as ${trustedBy()}.` : "Confirm the top-ranked source automatically; your name is recorded." })));
}
