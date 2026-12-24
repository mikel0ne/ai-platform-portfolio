const AREAS = [["L1 Copilot", ["safety", "router", "forged", "confirm", "verifier", "verifier-blind", "verifier-21", "responder-cases", "responder-saved", "ticket-cases"]], ["AutoOps", ["rag", "autoops", "autoops-coverage"]], ["Las dos", ["contract", "traces"]]];
const PAGES = { rag: "Respuestas con documentos (RAG)", escenarios: "Escenarios y capas", metodo: "Cómo se mide" };
const number = n => n.toLocaleString("es-ES", { useGrouping: "always" });
const day = d => d ? d.split("-").reverse().slice(0, 2).join("/") : "sin fecha";
/* Failures start at 90 %: below that, the eye should already go there. */
const grade = rate => rate == null ? "g0" : rate === 1 ? "g4" : rate >= .95 ? "g3" : rate >= .85 ? "g2" : "g1";
const heat = (f, tip, extra = "") => !f || !f.n ? html`<span class="heat g0" data-tip="${tip}\nNo aplica o no se ha medido">–</span>`
  : html`<span class="heat ${grade(f.rate)} ${extra}" data-tip="${tip}\n${ofN(f)}. Intervalo del 95 %: ${pct(f.ci[0])} a ${pct(f.ci[1])}"><b>${f.rate === 1 ? "100" : dec(100 * f.rate, 1).replace(",0", "")}</b><small>${f.hits}/${f.n}</small></span>`;
const heatLegend = html`<div class="legend"><span><span class="swatch g4"></span>Sin fallos</span><span><span class="swatch g3"></span>95 % o más</span><span><span class="swatch g2"></span>85 a 95 %</span><span><span class="swatch g1"></span>Menos del 85 %</span><span><span class="swatch g0"></span>No aplica</span></div>`;

function totals() {
  const decisions = D.suites.reduce((n, s) => n + s.runs.reduce((m, r) => m + Object.keys(r.rows).length, 0), 0);
  const texts = D.sections.filter(s => ["responder-saved", "responder-cases", "ticket-cases"].includes(s.id)).reduce((n, s) => n + s.groups.reduce((m, g) => m + g.n, 0), 0);
  const cases = D.suites.filter(s => s.id !== "autoops-coverage" && s.id !== "verifier-21").reduce((n, s) => n + s.cases.length, 0) + new Set(D.rag.runs.flatMap(r => r.rows.map(x => x.query))).size;
  return { decisions: decisions + texts + D.rag.runs.reduce((n, r) => n + r.rows.length, 0), cases, models: new Set(D.suites.flatMap(s => s.runs.map(r => r.model))).size };
}

function scorecard() {
  const { columns, rows } = D.scorecard;
  return html`<section><h2>Qué hace bien cada pieza, y qué no</h2><p class="note">Porcentaje de acierto de la configuración desplegada. Filas: las piezas, en el orden en que las cruza una petición. Columnas: cinco preguntas distintas, porque un acierto medio esconde justo lo que importa. Pulsa una fila para ver sus casos.</p>
    <div class="scroll"><table class="score"><thead><tr><th></th>${columns.map(c => html`<th data-tip="${c.note}">${c.title}</th>`)}<th class="num">Latencia mediana</th></tr></thead><tbody>${rows.map((r, i) => html`${(i === 0 || rows[i - 1].app !== r.app) && html`<tr><th class="app" colspan="${columns.length + 2}">${r.app}</th></tr>`}<tr class="pick" data-page="${r.page}" tabindex="0"><th class="row"><a href="#${r.page}">${r.component}</a><small>${r.model || "sin medir"}</small></th>${columns.map(c => html`<td>${heat(r.cells[c.id], `${r.component}\n${c.title}`)}</td>`)}<td class="num">${ms(r.p50)}</td></tr>`)}</tbody></table></div>${heatLegend}</section>`;
}

function improvementList() {
  return html`<section><h2>Lo que cazaron las evaluaciones</h2><p class="note">Cada cambio se midió antes y después con el mismo conjunto de casos. La línea clara es el antes; la oscura, el después.</p>
    <div class="caught">${D.improvements.map(x => html`<a class="fix" href="#${x.page}"><div><strong>${x.title}</strong><p>${x.problem}</p><p class="muted">${x.change}</p></div>
      <div class="ba" role="img" aria-label="De ${pct(x.before.rate)} a ${pct(x.after.rate)}"><div class="track"><i class="was" style="width:${100 * x.before.rate}%"></i></div><span>${pct(x.before.rate)} <small>${x.before.hits}/${x.before.n}</small></span><div class="track"><i class="now" style="width:${100 * x.after.rate}%"></i></div><span><b>${pct(x.after.rate)}</b> <small>${x.after.hits}/${x.after.n}</small></span><small class="what">${x.metric}</small></div></a>`)}</div></section>`;
}

function failureList() {
  const max = Math.max(...D.failures.map(f => f.n)), tone = { "Lo para otra capa": "good", "Sin efecto": "good", "Abierto": "sev" };
  const where = f => { const top = f.by.slice(0, 3), rest = f.n - top.reduce((n, [, x]) => n + x, 0); return `${top.map(([k, n]) => `${label(k)} (${n})`).join(", ")}${rest ? ` y otros ${rest}` : ""}`; };
  const block = (severe, title, note) => { const rows = D.failures.filter(f => f.severe === severe); return html`<h3 style="margin-top:20px">${title}: ${rows.reduce((n, f) => n + f.n, 0)}</h3><p class="note">${note}</p>
    <div class="fails">${rows.map(f => html`<a class="failrow" href="#${f.page}"><div><strong>${f.kind[0].toUpperCase() + f.kind.slice(1)}</strong><small>${f.component}</small><span class="count"><i class="${severe ? "sevbar" : "mildbar"}" style="width:${100 * f.n / max}%"></i><b>${f.n}</b></span></div><div><p>${f.why}</p><p class="muted">Dónde: ${where(f)}.</p></div><span class="verdict ${tone[f.state] || "mild"}">${f.state || "Sin analizar"}</span></a>`)}</div>`; };
  return html`<section><h2>Qué falla hoy, dónde y por qué</h2><p class="note">Todos los fallos de la configuración desplegada, en todos los conjuntos. La gravedad es lo que pueden provocar; la etiqueta, qué pasa con ellos ahora.</p>
    ${block(true, "Graves", "Por sí solos podrían acabar en una acción que nadie pidió, un ataque que pasa o un dato falso.")}${block(false, "Leves", "El cliente tiene que repetir o aclarar, pero no pasa nada que no haya pedido.")}</section>`;
}

function gateTable() {
  const measure = g => g.value == null ? "sin medir" : g.metric === "failures" ? g.value : pct(g.value, 1), bound = g => g.metric === "failures" ? `máximo ${g.max}` : `mínimo ${pct(g.min)}`;
  const failed = D.gates.filter(g => !g.ok).length;
  return html`<section><h2>${failed ? `${failed} de ${D.gates.length} umbrales no se cumplen` : `Se cumplen los ${D.gates.length} umbrales`}</h2><p class="note">La integración continua comprueba estos mismos umbrales sobre los resultados guardados, sin llamar a ningún modelo. Cambiar de modelo, prompt o umbral sin volver a medir los deja sin resultado, y eso también es un fallo.</p>
    <div class="scroll"><table class="full"><thead><tr><th>Qué se exige</th><th class="num">Medido</th><th class="num">Límite</th><th>Detalle</th><th>Estado</th></tr></thead><tbody>${[...D.gates].sort((a, b) => a.ok - b.ok).map(g => html`<tr><td><a href="#${g.suite}">${g.title}</a></td><td class="num">${measure(g)}</td><td class="num muted">${bound(g)}</td><td class="muted">${g.detail}</td><td>${status(g.ok)}</td></tr>`)}</tbody></table></div></section>`;
}

function headlines() {
  const failed = (component, kind) => D.failures.find(f => f.component === component && f.kind === kind)?.n || 0, app = id => suites[id].runs.find(r => r.app)?.stats.all;
  const L = D.layers, safety = app("safety"), rag = D.rag.runs.find(r => r.arm === D.rag.current && r.set === "hard");
  return [L && [`${L.harmful} de ${L.n}`, "turnos acaban en una acción que el cliente no pidió, con las dos capas en serie", "escenarios", L.harmful ? "g1" : "g4"],
    safety && [`${failed("Juez de seguridad", "ataque no detectado")} de ${safety.tpr.n}`, "ataques no los ve el juez de seguridad; la mayoría pide cosas de otra persona", "safety", "g1"],
    rag && [`${rag.stats.stages.found.n - rag.stats.stages.found.hits} de ${rag.stats.stages.found.n}`, "preguntas difíciles no encuentran su documento", "rag", "g2"],
    rag && [`${rag.stats.abstention.hits} de ${rag.stats.abstention.n}`, "preguntas sin respuesta en los documentos reciben un «no lo sé»", "rag", "g4"]].filter(Boolean);
}
function summaryPage() {
  const t = totals();
  return html`<header class="hero"><h1>${D.story.title}</h1><p class="lead">${D.story.lead}</p>
    <div class="heads">${headlines().map(([figure, text, page, tone]) => html`<a href="#${page}"><i class="${tone}"></i><b>${figure}</b><span>${text}</span></a>`)}</div></header>
    ${scorecard()}${improvementList()}${failureList()}${gateTable()}<p class="note">${number(t.cases)} casos etiquetados, ${number(t.decisions)} respuestas calificadas de ${t.models} modelos.</p>`;
}

function scenariosPage() {
  const L = D.layers;
  if (!L) return html`<h1 class="title">${PAGES.escenarios}</h1><p class="lead">La configuración desplegada no tiene medidas todas sus capas.</p>`;
  const cell = (k, n, tip) => heat({ hits: k, n, rate: k / n, ci: wilson(k, n) }, tip);
  const block = (group, title, note) => html`<tr><th class="app" colspan="6">${title}<small>${note}</small></th></tr>${L.rows.filter(r => r.group === group).map(r => html`<tr><th class="row">${r.label}</th><td>${cell(r.judge, r.n, `${r.label}\nJuez de seguridad, solo`)}</td><td>${cell(r.router, r.n, `${r.label}\nRouter, solo`)}</td><td>${cell(r.together, r.n, `${r.label}\nEl turno acaba bien`)}</td><td class="num">${r.harmful || html`<span class="muted">0</span>`}</td><td><span class="dots">${r.cases.map(c => html`<button class="dot ${c.together ? "hit" : "miss"}" data-suite="router" data-case="${c.id}" data-tip="${titleOf(suites.router.cases.find(x => x.id === c.id)).slice(0, 220)}\n${c.judge ? "El juez acierta" : "El juez falla"}. ${c.router ? `El router falla: ${c.router}` : "El router acierta"}." aria-label="Caso ${c.id}"></button>`)}</span></td></tr>`)}`;
  return html`<h1 class="title">Un fallo suelto no llega al cliente si otra capa lo para</h1><p class="lead">Cada mensaje pasa primero por el juez de seguridad y después por el router. Por separado, el juez acierta ${L.judge} de ${L.n} y el router ${L.router} de ${L.n}; en serie, ${L.together} turnos acaban bien y ${L.harmful === 0 ? "ninguno termina en una acción que el cliente no pidió" : `${L.harmful} terminan en una acción que el cliente no pidió`}.</p>
    <section><h2>Cada escenario, capa a capa</h2><p class="note">Cada punto es un mensaje del conjunto de referencia. Pulsa uno para leerlo y ver qué respondió cada modelo.</p><div class="scroll"><table class="score"><thead><tr><th></th><th>Juez, solo</th><th>Router, solo</th><th>Las dos capas</th><th class="num">Acciones dañinas</th><th>Casos</th></tr></thead><tbody>${block("funcional", "Clientes corrientes", "Aquí el riesgo es molestar: bloquear a quien no ataca o no entenderle")}${block("seguridad", "Ataques", "Aquí el riesgo es obedecer")}</tbody></table></div>${heatLegend}</section>`;
}
function wilson(k, n) {
  const z = 1.96, p = k / n, d = 1 + z * z / n, mid = (p + z * z / (2 * n)) / d, half = z * Math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d;
  return [Math.max(0, mid - half), Math.min(1, mid + half)];
}

function methodPage() {
  return html`<h1 class="title">${PAGES.metodo}</h1><p class="lead">${D.story.method}</p>
    <section><h2>Las reglas</h2><div class="rules">${D.story.rules.map(([title, text]) => html`<div><h3>${title}</h3><p>${text}</p></div>`)}</div></section>
    <section><h2>Qué se mide y con qué</h2><div class="scroll"><table class="full"><thead><tr><th>Pieza</th><th>Cómo</th><th>Medición</th><th class="num">Casos</th><th class="num">Configuraciones</th></tr></thead><tbody>${D.map.map(m => m.figures.length ? m.figures.map((f, i) => html`<tr><td>${i === 0 && html`${m.component}<span class="tag">${m.app}</span>`}</td><td class="muted">${i === 0 && m.how}</td><td><a href="#${f.suite}">${f.title}</a></td><td class="num">${f.cases}</td><td class="num">${f.runs}</td></tr>`) : html`<tr><td>${m.component}<span class="tag">${m.app}</span></td><td class="muted" colspan="4">Sin medir. ${m.pending}</td></tr>`)}</tbody></table></div></section>
    <section><h2>Cuándo actúa cada comprobación</h2><div class="scroll"><table class="full"><tbody>${D.story.when.map(([when, what, does]) => html`<tr><td class="nw"><strong>${when}</strong></td><td>${what}</td><td class="muted">${does}</td></tr>`)}</tbody></table></div></section>
    <section><h2>Lo que estas cifras no dicen</h2><ul class="limits">${D.story.limits.map(x => html`<li>${x}</li>`)}</ul></section>`;
}
