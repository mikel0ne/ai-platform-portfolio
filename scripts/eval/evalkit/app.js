const current = () => decodeURIComponent(location.hash.slice(1)) || "resumen";
function render(top) {
  const id = current(), link = (key, label) => html`<a href="#${key}" ${key === id ? new Html('aria-current="page"') : ""}>${label}</a>`;
  const titled = x => suites[x]?.title || sections[x]?.title || PAGES[x];
  document.getElementById("nav").innerHTML = html`<a class="brand" href="#resumen">Evaluaciones</a><p>Generado el ${D.generated}</p><details class="menu" ${innerWidth > 900 ? new Html("open") : ""}><summary>Secciones</summary>${link("resumen", "Resumen")}${link("escenarios", PAGES.escenarios)}${link("metodo", PAGES.metodo)}${AREAS.map(([area, ids]) => html`<h2>${area}</h2>${ids.filter(x => suites[x] || sections[x] || x === "rag").map(x => link(x, titled(x)))}`)}</details>${sections.traces && html`<p style="margin-top:20px">Incluye conversaciones reales: no publicar este fichero.</p>`}`;
  const keep = [...document.querySelectorAll("main .scroll")].map(x => [x.scrollLeft, x.scrollTop]);
  const page = { rag: ragPage, escenarios: scenariosPage, metodo: methodPage }[id];
  document.getElementById("main").innerHTML = suites[id] ? suitePage(suites[id]) : sections[id] ? checksPage(sections[id]) : page ? page() : summaryPage();
  if (top) scrollTo(0, 0); else document.querySelectorAll("main .scroll").forEach((x, i) => keep[i] && x.scrollTo(...keep[i]));
  moveSweep();
}
document.addEventListener("click", e => {
  const at = q => e.target.closest(q), s = suites[current()], v = s && state(s);
  if (at("[data-close]") || e.target.id === "dialog") return document.getElementById("dialog").close();
  if (at("[data-case]")) return openCase(suites[at("[data-case]").dataset.suite] || s, at("[data-case]").dataset.case);
  if (at("[data-query]")) return openQuery(at("[data-query]").dataset.query);
  if (at("[data-page]")) { location.hash = at("[data-page]").dataset.page; return; }
  if (at("[data-set]")) { ragView.set = at("[data-set]").dataset.set; return render(); }
  if (at("[data-arm]")) { ragView.arm = at("[data-arm]").dataset.arm; return render(); }
  if (at("[data-run]")) { v.run = +at("[data-run]").dataset.run; v.filter = null; return render(); }
  if (at("[data-goto]")) { v.scope = at("[data-goto]").dataset.goto; v.filter = null; return render(true); }
  if (at("[data-clear]")) { v.filter = null; return render(); }
  if (at("[data-e]")) { v.filter = { e: at("[data-e]").dataset.e, g: at("[data-e]").dataset.g }; return render(); }
  if (at("[data-check]")) { view[current()].pick = { check: at("[data-check]").dataset.check, group: at("[data-check]").dataset.group }; render(); document.getElementById("examples").scrollIntoView({ block: "nearest" }); }
});
document.addEventListener("keydown", e => { if (e.key === "Enter" && e.target.matches("tr.pick")) e.target.click(); });
document.addEventListener("change", e => {
  const s = suites[current()], v = s && state(s), d = e.target.dataset;
  if (d.scope !== undefined) { v.scope = e.target.value; v.filter = null; } else if (d.toggle) v[d.toggle] = e.target.checked; else if (d.side) v[d.side] = +e.target.value; else return;
  render();
});
document.addEventListener("input", e => e.target.id === "slider" && moveSweep());
const tip = document.getElementById("tip");
document.addEventListener("pointermove", e => {
  const target = e.target.closest?.("[data-tip]");
  tip.style.display = target ? "block" : "none";
  if (!target) return;
  tip.textContent = target.dataset.tip;
  tip.style.left = `${Math.min(e.clientX + 14, innerWidth - tip.offsetWidth - 8)}px`;
  tip.style.top = `${Math.min(e.clientY + 16, innerHeight - tip.offsetHeight - 8)}px`;
});
addEventListener("hashchange", () => render(true));
render(true);
