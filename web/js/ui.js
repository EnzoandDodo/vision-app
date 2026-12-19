// 簡單的對話框元件（底部彈出）
const back = () => document.getElementById("sheetBack");
const sheetEl = () => document.getElementById("sheet");
let onCloseCb = null;

export function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (k === "class") el.className = v;
    else if (k === "html") el.innerHTML = v;
    else if (v === true) el.setAttribute(k, "");
    else if (v !== false && v != null) el.setAttribute(k, v);
  }
  for (const c of children.flat()) if (c != null && c !== false) el.append(c instanceof Node ? c : String(c));
  return el;
}

export function closeSheet() {
  back().hidden = true;
  sheetEl().replaceChildren();
  const cb = onCloseCb;
  onCloseCb = null;
  cb?.();
}

/** buttons: [{label, kind: 'primary'|'danger', onClick, keepOpen}] */
export function sheet(title, body, buttons = [{ label: "關閉" }], onClose = null) {
  if (!back().hidden) closeSheet();
  onCloseCb = onClose;
  const btns = h("div", { class: "buttons" }, buttons.map((b) => h("button", {
    class: b.kind || "",
    onclick: async () => { if (!b.keepOpen) closeSheet(); await b.onClick?.(); },
  }, b.label)));
  sheetEl().replaceChildren(h("h2", {}, title), ...[body].flat(Infinity).filter(Boolean), btns);
  back().hidden = false;
  sheetEl().scrollTop = 0;
}

/** items: [{label, sub, onClick}] */
export function listSheet(title, items, buttons = [{ label: "關閉" }], intro = null) {
  sheet(title, [intro, ...items.map((it) => h("button", { class: "item", onclick: () => { if (!it.keepOpen) closeSheet(); it.onClick?.(); } },
    it.label, it.sub ? h("span", { class: "row sub", style: "border:0;padding:2px 0 0;display:block;color:#9a9aa0;font-size:12px" }, it.sub) : null))], buttons);
}

export function confirmSheet(title, text, okLabel, onOk, kind = "danger") {
  sheet(title, h("p", {}, text), [{ label: "取消" }, { label: okLabel, kind, onClick: onOk }]);
}

export function toggleRow(label, sub, value, onChange, disabled = false) {
  const input = h("input", { type: "checkbox", checked: !!value && !disabled, disabled, onchange: (e) => onChange(e.target.checked) });
  return h("div", { class: "row" + (disabled ? " disabled" : "") },
    h("div", { class: "label" }, label, sub ? h("span", { class: "sub" }, sub) : null),
    h("label", { class: "switch" }, input, h("span")));
}

export function initSheet() {
  back().addEventListener("click", (e) => { if (e.target === back()) closeSheet(); });
}

let toastTimer = 0;
export function toast(text, ms = 2500) {
  const t = document.getElementById("toast");
  t.textContent = text;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, ms);
}
