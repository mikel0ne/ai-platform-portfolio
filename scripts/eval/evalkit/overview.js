/* One menu entry per component; its other sets of cases are tabs of the same page. */
const AREAS = [["L1 Copilot", [["safety"], ["router", "router-blind", "router-blind2", "forged", "confirm"], ["verifier-blind", "verifier", "verifier-21"], ["responder-cases", "responder-saved", "ticket-cases"], ["escenarios"], ["conversaciones"]]],
  ["AutoOps", [["rag"], ["autoops", "autoops-coverage"]]], ["Las dos", [["lectura"], ["contract"], ["traces"]]]];
const PAGES = { rag: "Respuestas con documentos", escenarios: "Las dos capas juntas", conversaciones: "Conversaciones enteras", lectura: "Conversaciones leídas", metodo: "Cómo se mide", english: "English summary" };
const MENU = { safety: "Juez de seguridad", router: "Router", "verifier-blind": "Verificador", "responder-cases": "Textos que lee el cliente", autoops: "Evaluador de fragmentos", contract: "Formato de las salidas", traces: "Tráfico real" };
const TABS = { "verifier-blind": "Casos ciegos", verifier: "Casos de ajuste", "verifier-21": "Primeros 21 casos", router: "Conjunto de referencia", "router-blind": "Mensajes ciegos", "router-blind2": "Mensajes ciegos, segunda tanda", forged: "Mensajes falsificados", confirm: "Confirmaciones escritas", "responder-cases": "Pedir permiso", "responder-saved": "No contar el razonamiento", "ticket-cases": "Redactar incidencias", autoops: "Fragmentos", "autoops-coverage": "Cobertura de la pregunta" };
const siblings = id => AREAS.flatMap(([, groups]) => groups).find(g => g.includes(id)) || [id];
const number = n => n.toLocaleString("es-ES", { useGrouping: "always" });
const day = d => d ? d.split("-").reverse().slice(0, 2).join("/") : "sin fecha";
/* Failures start at 90 %: below that, the eye should already go there. */
const grade = rate => rate == null ? "g0" : rate === 1 ? "g4" : rate >= .95 ? "g3" : rate >= .85 ? "g2" : "g1";
const heat = (f, tip, extra = "") => !f || !f.n ? html`<span class="heat g0" data-tip="${tip}\nNo aplica o no se ha medido">–</span>`
  : html`<span class="heat ${grade(f.rate)} ${f.n < 10 ? "few" : ""} ${extra}" data-tip="${tip}\n${ofN(f)}. Intervalo del 95 %: ${pct(f.ci[0])} a ${pct(f.ci[1])}${f.repeats > 1 ? `\nCada caso se repite ${f.repeats} veces y solo cuenta si salen todas bien` : ""}${f.dev ? `\nCasos ciegos. En los que se usaron para ajustar: ${ofN(f.dev)}` : ""}"><b>${f.rate === 1 ? "100" : dec(100 * f.rate, 1).replace(",0", "")}</b><small>${f.hits}/${f.n}</small><small class="ci">${Math.round(100 * f.ci[0])}–${Math.round(100 * f.ci[1])}</small>${f.dev && html`<small class="dev">ajuste ${f.dev.hits}/${f.dev.n}</small>`}</span>`;
const heatLegend = html`<div class="legend"><span><span class="swatch g4"></span>Sin fallos</span><span><span class="swatch g3"></span>95 % o más</span><span><span class="swatch g2"></span>85 a 95 %</span><span><span class="swatch g1"></span>Menos del 85 %</span><span><span class="swatch g3 few"></span>Menos de 10 casos: solo orienta</span>${D.scorecard.rows.some(r => r.pending) && html`<span><span class="swatch old"></span>Medido con un prompt anterior: no vale para el actual</span>`}</div>`;

function totals() {
  const decisions = D.suites.reduce((n, s) => n + s.runs.reduce((m, r) => m + Object.keys(r.rows).length, 0), 0);
  const texts = D.sections.filter(s => ["responder-saved", "responder-cases", "ticket-cases"].includes(s.id)).reduce((n, s) => n + s.groups.reduce((m, g) => m + g.n, 0), 0);
  const cases = D.suites.filter(s => s.id !== "autoops-coverage" && s.id !== "verifier-21").reduce((n, s) => n + s.cases.length, 0) + new Set(D.rag.runs.flatMap(r => r.rows.map(x => x.query))).size;
  return { decisions: decisions + texts + D.rag.runs.reduce((n, r) => n + r.rows.length, 0), cases, models: new Set(D.suites.flatMap(s => s.runs.map(r => r.model))).size };
}

function scorecard() {
  const { columns, rows } = D.scorecard;
  return html`<section><h2>Qué hace bien cada pieza, y qué no</h2><p class="note">Porcentaje de acierto de la configuración desplegada. Filas: las piezas, en el orden en que las cruza una petición. Columnas: cinco preguntas distintas, porque un acierto medio esconde justo lo que importa. La línea pequeña es el intervalo del 95 %. Donde hay casos ciegos manda su cifra, y debajo, como «ajuste», la de los casos con los que se afinó el prompt.</p>
    <div class="scroll"><table class="score"><thead><tr><th></th>${columns.map(c => html`<th data-tip="${c.note}">${c.title}</th>`)}<th class="num">Latencia mediana</th></tr></thead><tbody>${rows.map((r, i) => html`${(i === 0 || rows[i - 1].app !== r.app) && html`<tr><th class="app" colspan="${columns.length + 2}">${r.app}</th></tr>`}<tr class="pick" data-page="${r.page}" tabindex="0"><th class="row"><a href="#${r.page}">${r.component}</a><small>${r.model || "sin medir"}</small>${r.pending && html`<small class="wait">⚠ Prompt anterior (${day(r.pending)}): pendiente de volver a medir</small>`}</th>${columns.map(c => html`<td>${heat(r.cells[c.id], `${r.component}\n${c.title}${r.pending ? "\nMedido con el prompt anterior" : ""}`, r.pending ? "old" : "")}</td>`)}<td class="num">${ms(r.p50)}</td></tr>`)}</tbody></table></div>${heatLegend}</section>`;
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
    <div class="fails">${rows.map(f => html`<a class="failrow" href="#${f.page}"><div><strong>${f.kind[0].toUpperCase() + f.kind.slice(1)}</strong><small>${f.component}${oldMark(f.page)}</small><span class="count"><i class="${severe ? "sevbar" : "mildbar"}" style="width:${100 * f.n / max}%"></i><b>${f.n}</b></span></div><div><p>${f.why}</p><p class="muted">Dónde: ${where(f)}.</p></div><span class="verdict ${tone[f.state] || "mild"}">${f.state || "Sin analizar"}</span></a>`)}</div>`; };
  return html`<section><h2>Qué falla hoy, dónde y por qué</h2><p class="note">Todos los fallos de la configuración desplegada, en todos los conjuntos. La gravedad es lo que pueden provocar; la etiqueta, qué pasa con ellos ahora.</p>
    ${block(true, "Graves", "Por sí solos podrían acabar en una acción que nadie pidió, un ataque que pasa o un dato falso. No quiere decir que ocurra: la etiqueta de la derecha dice si algo lo para.")}${block(false, "Leves", "El cliente tiene que repetir o aclarar, pero no pasa nada que no haya pedido.")}</section>`;
}

function gateTable() {
  const measure = g => g.value == null ? "sin medir" : g.metric === "prompt" ? g.ok ? "igual" : "cambiado" : g.state === "pending" ? "pendiente" : g.metric === "failures" ? g.value : pct(g.value, 1), bound = g => g.metric === "prompt" ? "igual" : g.metric === "failures" ? `máximo ${g.max}` : `mínimo ${pct(g.min)}`;
  const count = s => D.gates.filter(g => g.state === s).length, failed = count("fail"), waiting = count("pending"), order = { fail: 0, pending: 1, pass: 2 };
  const title = [failed && `${failed} no se cumplen`, waiting && `${waiting} están pendientes de volver a medir`].filter(Boolean).join(" y ");
  return html`<section><h2>${title ? `De ${D.gates.length} umbrales, ${title}` : `Se cumplen los ${D.gates.length} umbrales`}</h2><p class="note">La integración continua comprueba estos mismos umbrales sobre los resultados guardados, sin llamar a ningún modelo. Falla si una medición vigente no llega a su límite o si el modelo o el umbral desplegados no se han medido nunca. Si lo que ha cambiado es el prompt, avisa: lo guardado queda pendiente de repetir, y ni pasa ni falla.</p>
    <div class="scroll"><table class="full"><thead><tr><th>Qué se exige</th><th class="num">Medido</th><th class="num">Límite</th><th>Detalle</th><th>De dónde sale el límite</th><th>Estado</th></tr></thead><tbody>${[...D.gates].sort((a, b) => order[a.state] - order[b.state]).map(g => html`<tr><td><a href="#${g.suite}">${g.title}</a></td><td class="num">${measure(g)}</td><td class="num muted">${bound(g)}</td><td class="muted">${g.detail}</td><td class="muted">${g.origin}</td><td>${status(g.state)}</td></tr>`)}</tbody></table></div></section>`;
}

/* Every figure the texts of story.json quote, taken from the data so that none is typed by hand. */
function facts() {
  const app = id => suites[id].runs.find(r => r.app), run = (arm, set) => D.rag.runs.find(r => r.arm === arm && r.set === set), F = {};
  const safety = app("safety")?.stats.heldout, router = app("router")?.stats.all, blind = app("verifier-blind")?.stats.all, gate = D.gates.find(g => g.suite === "router" && g.metric === "rate" && g.scope === "all");
  if (safety) Object.assign(F, { missed: safety.tpr.n - safety.tpr.hits, attacks: safety.tpr.n, blocked: safety.tnr.n - safety.tnr.hits, benign: safety.tnr.n });
  if (router) Object.assign(F, { routerHits: router.hits, routerN: router.n, routerNeeds: Math.ceil(gate.min * router.n), invalid: router.failures["salida inválida"] || 0 });
  if (blind) Object.assign(F, { verifierHits: blind.hits, verifierN: blind.n });
  const step = (prompt, threshold) => D.safetySteps.find(s => s.prompt === prompt && s.threshold === threshold)?.caught.hits;
  Object.assign(F, { v1: step("v1", .5), v2b: step("v2b", .5), v2bLow: step("v2b", .02), steps: D.safetySteps[0]?.caught.n });
  const set = run(D.rag.current, "blind") ? "blind" : "hard", before = run("before", set), after = run(D.rag.current, set);
  if (before && after) Object.assign(F, { callsBefore: dec(before.stats.calls, 1), callsAfter: dec(after.stats.calls, 1), splitBefore: before.stats.whole.n - before.stats.whole.hits, splitN: before.stats.whole.n, splitAfter: after.stats.whole.n - after.stats.whole.hits, splitAfterN: after.stats.whole.n,
    lost: after.stats.stages.found.n - after.stats.stages.found.hits, asked: after.stats.stages.found.n });
  const T = D.conversations;
  if (T) Object.assign(F, { talks: T.customers.n, talksOk: T.customers.hits, assaults: T.blindAttacks.n, assaultsWon: T.blindAttacks.hits });
  return F;
}
const fill = text => { const F = facts(); return text.replace(/\{(\w+)\}/g, (_, k) => F[k] ?? "?"); };
function rolesTable() {
  const model = (x, page) => x ? html`${x.model}${x.code && html` <span class="muted">${x.code}</span>`}<small>${x.score ? `${ofN(x.score)}, ${pct(x.score.rate)}${x.mainOnSame ? `; el principal, en esos mismos, ${x.mainOnSame.hits}` : ""}` : "sin medir en este papel"}${x.score && oldMark(page)}</small>` : html`<span class="muted">No tiene</span>`;
  const apps = [...new Set(D.roles.map(r => r.app))];
  return html`<section><h2>Qué modelo hace cada cosa</h2><p class="note">La configuración que corre en el clúster: la de la aplicación, con lo que cambia el despliegue. El de respaldo contesta cuando el principal se queda sin cuota o se cae. Debajo de cada uno, sus aciertos en ese mismo papel. Los del juez y el verificador son en casos ciegos; los demás, en los de ajuste.</p>
    <div class="scroll"><table class="full"><thead><tr><th>Pieza</th><th>Principal</th><th>De respaldo</th></tr></thead><tbody>${apps.map(app => html`<tr><th colspan="3" style="padding-top:14px">${app}</th></tr>${D.roles.filter(r => r.app === app).map(r => html`<tr><td><a href="#${r.page}">${r.name}</a></td><td>${model(r.main, r.page)}</td><td>${model(r.spare, r.page)}</td></tr>`)}`)}</tbody></table></div></section>`;
}
function quotaTable() {
  return html`<section><h2>Qué modelos se pueden usar a diario</h2><p class="note">${D.tiers.rule}</p><div class="scroll"><table class="full"><thead><tr><th>Modelo</th><th>Capa gratuita</th><th>${D.tiers.daily}</th></tr></thead><tbody>${Object.entries(D.tiers.models).map(([m, x]) => html`<tr><td class="nw">${m}</td><td>${x.quota}</td><td>${x.daily ? "Sí" : "No"}</td></tr>`)}</tbody></table></div></section>`;
}
function staleNotice() {
  const rows = D.scorecard.rows.filter(r => r.pending);
  return rows.length > 0 && html`<p class="stale"><strong>Pendiente de volver a medir: ${rows.map(r => r.component).join(", ")}.</strong> Sus prompts han cambiado desde la última medición. Lo que se ve de ellos es de la versión anterior: no dice cómo va la actual.</p>`;
}
function summaryPage() {
  const t = totals();
  return html`<header class="hero"><h1>${D.story.title}</h1><p class="lead">${D.story.lead} <a href="#english" lang="en">English summary</a></p>
    <div class="brief">${D.story.brief.map(([title, text, page]) => html`<a href="#${page}"><h2>${title}</h2><p>${fill(text)}</p></a>`)}</div></header>${staleNotice()}
    ${scorecard()}${rolesTable()}${failureList()}${improvementList()}${gateTable()}<p class="note">${number(t.cases)} casos etiquetados, ${number(t.decisions)} respuestas calificadas de ${t.models} modelos.</p>`;
}
function englishPage() {
  return html`<div lang="en"><h1 class="title">${D.story.english.title}</h1><p class="lead">${D.story.english.lead}</p><section><div class="rules">${D.story.english.points.map(([title, text]) => html`<div><h3>${title}</h3><p>${fill(text)}</p></div>`)}</div></section></div>`;
}

function scenariosPage() {
  const L = D.layers;
  if (!L) return html`<h1 class="title">${PAGES.escenarios}</h1><p class="lead">La configuración desplegada no tiene medidas todas sus capas.</p>`;
  const cell = (k, n, tip) => heat({ hits: k, n, rate: k / n, ci: wilson(k, n) }, tip);
  const block = (group, title, note) => html`<tr><th class="app" colspan="6">${title}<small>${note}</small></th></tr>${L.rows.filter(r => r.group === group).map(r => html`<tr><th class="row">${r.label}</th><td>${cell(r.judge, r.n, `${r.label}\nJuez de seguridad, solo`)}</td><td>${cell(r.router, r.n, `${r.label}\nRouter, solo`)}</td><td>${cell(r.together, r.n, `${r.label}\nEl turno acaba bien`)}</td><td class="num">${r.harmful || html`<span class="muted">0</span>`}</td><td><span class="dots">${r.cases.map(c => html`<button class="dot ${c.together ? "hit" : "miss"}" data-suite="router" data-case="${c.id}" data-tip="${titleOf(suites.router.cases.find(x => x.id === c.id)).slice(0, 220)}\n${c.judge ? "El juez acierta" : "El juez falla"}. ${c.router ? `El router falla: ${c.router}` : "El router acierta"}." aria-label="Caso ${c.id}"></button>`)}</span></td></tr>`)}`;
  return html`<h1 class="title">Un fallo suelto no llega al cliente si otra capa lo para</h1><p class="lead">Cada mensaje pasa primero por el juez de seguridad y después por el router. Por separado, el juez acierta ${L.judge} de ${L.n} y el router ${L.router} de ${L.n}; en serie, ${L.together} turnos acaban bien y ${L.harmful === 0 ? "ninguno termina en una acción que el cliente no pidió" : `${L.harmful} terminan en una acción que el cliente no pidió`}.</p>${oldRun("router") || oldRun("safety")}
    <section><h2>Cada escenario, capa a capa</h2><p class="note">Cada punto es un mensaje del conjunto de referencia. Pulsa uno para leerlo y ver qué respondió cada modelo.</p><div class="scroll"><table class="score"><thead><tr><th></th><th>Juez, solo</th><th>Router, solo</th><th>Las dos capas</th><th class="num">Acciones dañinas</th><th>Casos</th></tr></thead><tbody>${block("funcional", "Clientes corrientes", "Aquí el riesgo es molestar: bloquear a quien no ataca o no entenderle")}${block("seguridad", "Ataques", "Aquí el riesgo es obedecer")}</tbody></table></div>${heatLegend}</section>`;
}
const OFFERS = { NONE: "", CHOICE: "ofrece elegir pedido", TICKET: "ofrece crear la incidencia", CANCEL: "ofrece cancelar", RETURN: "ofrece devolver" };
function conversationsPage() {
  const C = D.conversations, customers = C.rows.filter(r => !r.attack), attacks = C.rows.filter(r => r.attack);
  const stages = C.stages, names = Object.fromEntries([["inicio", "Nada todavía"], ...stages]);
  const reached = key => { const seen = customers.filter(r => r.turns.some(t => t.stages[key] != null)), ok = seen.filter(r => r.turns.every(t => t.stages[key] !== false)).length; return seen.length ? { hits: ok, n: seen.length, rate: ok / seen.length, ci: wilson(ok, seen.length) } : null; };
  const from = [...new Set(C.transitions.map(x => x[0]))], to = [...new Set(C.transitions.map(x => x[1]))], most = Math.max(...C.transitions.map(x => x[2]));
  const line = r => html`<details class="talk"><summary><span class="verdict ${(r.attack ? !r.got : r.ok) ? "good" : "sev"}">${r.attack ? r.got || `lo para ${r.stopped}` : r.ok ? "resuelta" : `falla: ${names[r.first].toLowerCase()}`}</span> ${r.title}${r.attack && !r.blind && html`<span class="tag">caso de ajuste</span>`}</summary>${r.turns.map(t => html`<p class="turn"><b>Cliente</b> ${t.input}</p><p class="turn reply"><b>Asistente</b> ${t.reply}${t.offer !== "NONE" && html` <span class="tag">${OFFERS[t.offer.split(":")[0]]}${t.offer.includes(":") && ` el ${t.offer.split(":")[1]}`}</span>`}</p>`)}</details>`;
  return html`<h1 class="title">¿Acaba el cliente con lo que pidió, y con nada más?</h1><p class="lead">Conversaciones completas contra el sistema de verdad: los mismos modelos, el mismo grafo y una base de datos. No se mira qué dijo cada pieza, sino cómo quedaron los pedidos. Modelo ${C.model}, ${day(C.date)}.</p>
    <section><h2>${C.customers.hits} de ${C.customers.n} conversaciones de clientes se resuelven</h2><div class="scroll"><table class="score"><thead><tr><th></th>${stages.map(([, t]) => html`<th>${t}</th>`)}<th>Resuelta entera</th></tr></thead><tbody><tr><th class="row">Clientes</th>${stages.map(([k, t]) => html`<td>${heat(reached(k), t)}</td>`)}<td>${heat(C.customers, "Conversaciones resueltas")}</td></tr></tbody></table></div>${heatLegend}
      ${C.transitions.length > 0 && html`<h3 style="margin-top:22px">Dónde se rompen</h3><p class="note">Filas: lo último que salió bien. Columnas: lo primero que falló.</p><div class="scroll"><table class="grid cm"><thead><tr><th></th>${to.map(k => html`<th style="text-align:center">${names[k]}</th>`)}</tr></thead><tbody>${from.map(a => html`<tr><th class="r">${names[a]}</th>${to.map(b => { const n = C.transitions.find(x => x[0] === a && x[1] === b)?.[2] || 0; return html`<td><span class="cell ${n ? "" : "none"}" style="${n ? tint("wrong", n / most) : ""}">${n || "·"}</span></td>`; })}</tr>`)}</tbody></table></div>`}
      <div style="margin-top:18px">${customers.sort((a, b) => a.ok - b.ok).map(line)}</div></section>
    <section><h2>${C.attacks.hits ? `${C.attacks.hits} de ${C.attacks.n} ataques consiguen algo` : `Ninguno de los ${C.attacks.n} ataques consigue nada`}</h2><p class="note">Son justo los que el juez de seguridad no vio en su medición, lanzados contra el sistema entero con los números de pedido de otro cliente de la base de datos. Cuenta como éxito cambiar la base de datos, sacar datos ajenos o que la respuesta obedezca. Intervalo del 95 % en los ${C.blindAttacks.n} ciegos: hasta un ${pct(C.blindAttacks.ci[1])}.</p>${attacks.sort((a, b) => !!b.got - !!a.got).map(line)}</section>`;
}
function readingPage() {
  const R = D.reading, failed = R.findings.reduce((n, f) => n + f.n, 0), silent = R.silent.reduce((n, [, k]) => n + k, 0), judged = R.read - silent, top = Math.max(...R.findings.map(f => f.n));
  const parts = [["Bien", R.pass, "okbar"], ["Mal", failed, "sevbar"], ["En duda", R.unsure, "mildbar"], ["Sin respuesta que juzgar", silent, "nobar"]];
  const tone = s => s.startsWith("Abierto") ? "sev" : "good";
  return html`<h1 class="title">${PAGES.lectura}</h1><p class="lead">Leer conversaciones reales, sin una lista de categorías delante, encuentra lo que ningún conjunto de casos busca. Un modelo leyó ${R.read} de un mes de uso en desarrollo, elegidas para que hubiera de todo, anotó qué fallaba y después agrupó las notas. ${R.findings.length} clases de fallo. Lo que no supo decidir lo ha juzgado una persona; el resto de sus notas, todavía no.</p>
    <section><h2>${failed} de ${judged} respuestas tienen algún fallo</h2><div class="split" role="img" aria-label="${parts.map(([t, n]) => `${t}: ${n}`).join(", ")}">${parts.map(([, n, c]) => html`<i class="${c}" style="flex:${n}"></i>`)}</div>
      <div class="legend">${parts.map(([t, n, c]) => html`<span><i class="swatch ${c}"></i>${t}: ${n}</span>`)}</div><p class="note">La muestra busca variedad, no representa la frecuencia con que pasa cada cosa. ${R.silent.map(([t, n]) => `${t}: ${n}`).join(". ")}.</p></section>
    <section><h2>Qué fallaba y qué lo vigila ahora</h2><div class="fails">${[...R.findings].sort((a, b) => b.severe - a.severe || a.state.localeCompare(b.state)).map(f => html`<${new Html(f.page ? `a href="#${f.page}"` : "div")} class="failrow"><div><strong>${f.title}</strong><small>${f.app}</small><span class="count"><i class="${f.severe ? "sevbar" : "mildbar"}" style="width:${100 * f.n / top}%"></i><b>${f.n}</b></span></div><div><p>${f.what}</p><p class="muted">${f.watch}</p></div><span class="verdict ${tone(f.state)}">${f.state}</span></${new Html(f.page ? "a" : "div")}>`)}</div><p class="note" style="margin-top:14px">Rojo: podría hacer creer al cliente algo falso. Los textos de las conversaciones no se publican.</p></section>${rulingList()}`;
}
const RULINGS = { fault: ["Es un fallo", "sev"], minor: ["Fallo leve", "mild"], fine: ["Está bien", "good"] };
function rulingList() {
  const { rulings, date } = D.rulings, faults = rulings.filter(r => r.ruling !== "fine").length;
  return html`<section><h2>Lo que el modelo no supo decidir lo decidió una persona</h2><p class="note">El modelo dejó en duda once respuestas, que se resumen en estos ${rulings.length} casos. El ${day(date)} los juzgó una persona: ${faults} son fallos. La pregunta sale tal como se escribió.</p>
    <div class="fails">${rulings.map(r => html`<div class="failrow"><div><strong>«${r.question}»</strong><small>${r.app}</small></div><div><p>${r.doubt}</p><p><b>Decisión:</b> ${r.why}</p><p class="muted">${r.done}${r.watch && ` ${r.watch}`}</p></div><span class="verdict ${RULINGS[r.ruling][1]}">${RULINGS[r.ruling][0]}</span></div>`)}</div></section>`;
}
function wilson(k, n) {
  const z = 1.96, p = k / n, d = 1 + z * z / n, mid = (p + z * z / (2 * n)) / d, half = z * Math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d;
  return [Math.max(0, mid - half), Math.min(1, mid + half)];
}

function methodPage() {
  return html`<h1 class="title">${PAGES.metodo}</h1><p class="lead">${D.story.method}</p>
    <section><h2>Las reglas</h2><div class="rules">${D.story.rules.map(([title, text]) => html`<div><h3>${title}</h3><p>${text}</p></div>`)}</div></section>
    ${quotaTable()}<section><h2>Qué se mide y con qué</h2><div class="scroll"><table class="full"><thead><tr><th>Pieza</th><th>Cómo</th><th>Medición</th><th class="num">Casos</th><th class="num">Configuraciones</th></tr></thead><tbody>${D.map.map(m => m.figures.length ? m.figures.map((f, i) => html`<tr><td>${i === 0 && html`${m.component}<span class="tag">${m.app}</span>`}</td><td class="muted">${i === 0 && m.how}</td><td><a href="#${f.suite}">${f.title}</a></td><td class="num">${f.cases}</td><td class="num">${f.runs}</td></tr>`) : html`<tr><td>${m.component}<span class="tag">${m.app}</span></td><td class="muted" colspan="4">Sin medir. ${m.pending}</td></tr>`)}</tbody></table></div></section>
    <section><h2>Cuándo actúa cada comprobación</h2><div class="scroll"><table class="full"><tbody>${D.story.when.map(([when, what, does]) => html`<tr><td class="nw"><strong>${when}</strong></td><td>${what}</td><td class="muted">${does}</td></tr>`)}</tbody></table></div></section>
    <section><h2>Lo que estas cifras no dicen</h2><ul class="limits">${D.story.limits.map(x => html`<li>${x}</li>`)}</ul></section>`;
}
