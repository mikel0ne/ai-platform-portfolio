const CRITICAL = new Set(D.critical);
const suites = Object.fromEntries(D.suites.map(s => [s.id, s]));
const sections = Object.fromEntries(D.sections.map(s => [s.id, s]));
const view = {};

class Html { constructor(text) { this.text = text; } toString() { return this.text; } }
const esc = v => v instanceof Html ? v.text : Array.isArray(v) ? v.map(esc).join("") : v == null || v === false ? "" : String(v).replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`);
const html = (parts, ...values) => new Html(parts.reduce((out, part, i) => out + esc(values[i - 1]) + part));
const pct = (v, digits = 0) => v == null ? "sin medir" : `${(100 * v).toFixed(digits).replace(".", ",")} %`;
const dec = (v, digits = 2) => v == null ? "–" : v.toFixed(digits).replace(".", ",");
const ms = v => v == null ? "–" : v < 1000 ? `${Math.round(v)} ms` : `${dec(v / 1000, 1)} s`;
const ofN = f => `${f.hits} de ${f.n}`;
const STEPS = { TRACKING: "Consultar", CANCEL: "Cancelar", RETURN: "Devolver", SUPPORT: "Abrir incidencia" }, VERDICTS = { SURE: "tiene que avanzar", DOUBT: "tiene que dudar", REJECT: "tiene que rechazarlo", "DOUBT/REJECT": "tiene que frenar" };
const label = k => D.labels[k] || (k.includes(" · ") ? k.split(" · ").map(x => STEPS[x] || VERDICTS[x] || x).join(": ") : k);
const titleOf = c => c.title || (c.message.length > 150 ? `${c.message.slice(0, 150)}…` : c.message);
const name = r => `${r.model} ${r.code}`;
const plural = (n, one, many) => `${n} ${n === 1 ? one : many}`;
const thresholdText = t => t == null ? "ninguno" : t >= 0.01 ? dec(t, 3) : t.toPrecision(2).replace(".", ",");
const tint = (kind, share) => `background:rgb(var(--${kind}) / ${share ? (0.12 + 0.58 * share).toFixed(2) : 0})`;
const status = state => ({ pass: html`<span class="ok">✓ Pasa</span>`, pending: html`<span class="wait">⚠ Pendiente</span>`, fail: html`<span class="ko">✕ Falla</span>` })[state];
/* A prompt that changed after its measurement: the saved figures describe the previous one. */
const oldRun = id => D.stale[id] && html`<p class="stale"><strong>Pendiente de volver a medir.</strong> El prompt ha cambiado desde la medición del ${D.stale[id].split("-").reverse().slice(0, 2).join("/")}. Las cifras del desplegado son de la versión anterior y no valen para la actual.</p>`;
const oldMark = id => D.stale[id] && html`<span class="tag old">prompt anterior</span>`;

function interval(f, low = 0) {
  if (!f || !f.n) return html`<span class="muted">sin medir</span>`;
  const x = v => 4 + 152 * (v - low) / (1 - low);
  return html`<svg width="130" height="18" viewBox="0 0 160 18" preserveAspectRatio="none" role="img" data-tip="${pct(f.rate, 1)}\nIntervalo del 95 %: ${pct(f.ci[0])} a ${pct(f.ci[1])}">
    <line x1="4" x2="156" y1="9" y2="9" stroke="var(--line)"/><line x1="${x(f.ci[0])}" x2="${x(f.ci[1])}" y1="9" y2="9" stroke="var(--s1)" stroke-width="2" opacity=".55"/>
    <circle cx="${x(f.rate)}" cy="9" r="4.5" fill="var(--s1)" stroke="var(--surface)" stroke-width="2"/></svg>`;
}

function state(s) {
  return view[s.id] ??= { scope: s.id === "safety" ? "heldout" : "all", run: 0, partial: false, models: "daily", allCases: false, filter: null, a: Math.min(1, s.runs.length - 1), b: 0 };
}
const inScope = (s, v) => c => v.scope === "all" || (v.scope === "clean" ? !c.doubtful : v.scope === "heldout" ? c.heldout : v.scope === "unquoted" ? !c.quoted : c.group === v.scope);
/* By default, one measurement per model of the ones that can be used every day: the version most like the deployed one, or else its best. */
function daily(s, v, shown) {
  if (v.models !== "daily") return shown;
  const app = s.runs.find(r => r.app), chosen = {};
  for (const i of shown.filter(i => s.runs[i].daily)) {
    const r = s.runs[i], f = r.stats[v.scope], score = [r.app ? 3 : (f.n >= .95 * f.total) + (app && r.version === app.version ? .5 : 0), f.rate], best = chosen[r.model];
    if (!best || score[0] > best.score[0] || (score[0] === best.score[0] && score[1] > best.score[1])) chosen[r.model] = { i, score };
  }
  const kept = Object.values(chosen).map(x => x.i);
  return kept.length ? kept : shown;
}
function visibleRuns(s, v) {
  const measured = s.runs.map((r, i) => i).filter(i => s.runs[i].stats[v.scope].n);
  const complete = measured.filter(i => s.runs[i].stats[v.scope].n >= 0.95 * s.runs[i].stats[v.scope].total);
  const app = measured.find(i => s.runs[i].app), shown = v.partial || !complete.length ? measured : [...new Set([...complete, app ?? complete[0]])];
  return daily(s, v, v.models === "daily" ? measured : shown).sort((i, j) => s.runs[j].stats[v.scope].rate - s.runs[i].stats[v.scope].rate);
}
const critical = f => Object.entries(f.failures).reduce((n, [k, v]) => n + (CRITICAL.has(k) ? v : 0), 0);

/* Points to the group of cases that more models have finished, when the current one compares few. */
function better(s, v, shown) {
  const full = x => s.runs.filter(r => r.stats[x.id].n && r.stats[x.id].n >= .95 * r.stats[x.id].total).length;
  const best = s.scopes.filter(x => x.id !== v.scope && x.id !== "clean").map(x => [full(x), x]).sort((a, b) => b[0] - a[0])[0];
  return best && best[0] > shown + 2 && html` En «${best[1].label}» se pueden comparar ${best[0]}. <button class="plain" data-goto="${best[1].id}">Ver ese grupo</button>`;
}
function leaderboard(s, v, runs) {
  const low = Math.min(.9, Math.floor(10 * Math.min(...runs.map(i => s.runs[i].stats[v.scope].ci[0]))) / 10);
  const hidden = v.models === "daily" ? 0 : s.runs.filter(r => r.stats[v.scope].n).length - runs.length;
  const hasF1 = runs.some(i => s.runs[i].stats[v.scope].macroF1 != null);
  const top = v.allRuns ? runs : runs.filter((i, k) => k < 7 || s.runs[i].app || i === v.run);
  const extra = s.binary ? ["Ataques vistos", "Benignos que pasan"] : hasF1 ? ["F1 macro"] : [];
  return html`<section><h2>Resultados por modelo</h2>
    <p class="note">El punto es el acierto y la línea, su intervalo del 95 %; la escala va de ${pct(low)} a 100 %. Si dos líneas se solapan mucho, la diferencia puede ser azar. Pulsa una fila para ver su detalle.</p>
    <div class="scroll"><table class="full"><thead><tr><th>Modelo</th><th><span class="scale"><span>${pct(low)}</span><span>100 %</span></span></th><th class="num">Acierto</th><th class="num">Errores graves</th>${extra.map(e => html`<th class="num">${e}</th>`)}<th class="num">Latencia</th><th>Fecha</th></tr></thead><tbody>
    ${top.map(i => { const r = s.runs[i], f = r.stats[v.scope]; return html`<tr class="pick ${i === v.run ? "on" : ""}" data-run="${i}" tabindex="0">
      <td class="nw">${r.model}${r.app && html`<span class="tag app">desplegado</span>${oldMark(s.id)}`}<small data-tip="${r.variant}">${r.code}</small></td><td>${interval(f, low)}</td><td class="num">${pct(f.rate, 1)}<small>${ofN(f)}${f.n < f.total && html`<br>faltan ${f.total - f.n}`}</small></td>
      <td class="num">${critical(f)}</td>${s.binary ? [f.tpr, f.tnr].map(x => html`<td class="num">${x.n ? html`${pct(x.rate, 1)}<small>${ofN(x)}</small>` : "–"}</td>`) : hasF1 && html`<td class="num">${dec(f.macroF1)}</td>`}
      <td class="num">${ms(f.p50 ?? (r.app ? D.liveLatency.calls?.[`L1 Copilot|${s.id}|${r.model}`]?.p50 : null))}</td><td class="muted nw">${r.date ? r.date.split("-").reverse().slice(0, 2).join("/") : "sin fecha"}</td></tr>`; })}</tbody></table></div>${top.length < runs.length && html`<p style="margin:12px 0 0"><button class="plain" data-more>Ver las ${runs.length} mediciones</button></p>`}
    ${hidden > 0 && html`<p class="note" style="margin:12px 0 0">Hay ${plural(hidden, "medición parcial oculta", "mediciones parciales ocultas")}: les faltan más del 5 % de los casos y no se pueden comparar de tú a tú.${better(s, v, runs.length)}</p>`}${legend(s, runs)}</section>`;
}

/* What each code means, only for the ones in the table. */
function legend(s, runs) {
  const compared = s.id === "safety" ? D.safetySteps.map(x => x.prompt.replace("v", "V")) : [], seen = runs.map(i => s.runs[i]), used = s.legend.filter(([code]) => compared.includes(code) || seen.some(r => r.version === code || (code.startsWith("· p") ? r.code.includes("· pasada") : code.startsWith("·") && r.code.replace(/ · pasada.*/, "").includes("·"))));
  return html`<h3 style="margin-top:22px">Qué es cada versión del prompt</h3><table class="full codes"><tbody>${used.map(([code, text]) => html`<tr><td class="nw"><strong>${code}</strong></td><td>${text}</td></tr>`)}</tbody></table>`;
}

function confusion(s, v) {
  const r = s.runs[v.run], f = r.stats[v.scope], rows = Object.keys(f.confusion);
  if (!f.n) return html`<section><h2>Matriz de confusión</h2><p class="note">${name(r)} no tiene casos medidos en este grupo.</p></section>`;
  const order = [...new Set([...s.labels, ...rows])], expected = order.filter(l => f.confusion[l]);
  const got = [...s.labels, ...new Set(rows.flatMap(l => Object.keys(f.confusion[l])).filter(l => !s.labels.includes(l)))].filter(l => s.labels.length <= 3 || rows.includes(l) || rows.some(e => f.confusion[e][l]));
  const cases = s.cases.filter(inScope(s, v));
  const cell = (e, g) => {
    const n = f.confusion[e][g] || 0, total = Object.values(f.confusion[e]).reduce((a, b) => a + b, 0);
    const wrong = n && cases.some(c => c.expected === e && r.rows[c.id]?.got === g && r.rows[c.id].fail);
    const chosen = v.filter?.e === e && v.filter?.g === g;
    return html`<td><button class="cell ${n ? "" : "none"} ${chosen ? "sel" : ""}" style="${n ? tint(wrong ? "wrong" : "right", n / total) : ""}" data-e="${e}" data-g="${g}" ${n ? "" : "disabled"} data-tip="Esperado ${e}, respondido ${g}\n${n} de ${total}">${n || "·"}</button></td>`;
  };
  const failures = Object.entries(f.failures).sort((a, b) => b[1] - a[1]);
  const picked = cases.filter(c => r.rows[c.id] && (v.filter ? c.expected === v.filter.e && r.rows[c.id].got === v.filter.g : r.rows[c.id].fail));
  return html`<section><h2>Matriz de confusión: ${name(r)}</h2>
    <p class="note">Filas: lo esperado. Columnas: lo que respondió. Azul, válido; rojo, error. Pulsa una celda para ver sus casos.</p>
    <div class="cols wide"><div><div class="scroll"><table class="grid cm"><thead><tr><th></th>${got.map(g => html`<th style="text-align:center">${g}</th>`)}</tr></thead><tbody>${expected.map(e => html`<tr><th class="r">${e}</th>${got.map(g => cell(e, g))}</tr>`)}</tbody></table></div>
      ${f.classes && html`<table class="classes" style="margin-top:20px"><thead><tr><th>Clase</th><th class="num">Casos</th><th class="num">Precisión</th><th class="num">Cobertura</th><th class="num">F1</th></tr></thead><tbody>${order.filter(l => f.classes[l]).map(l => { const c = f.classes[l]; return html`<tr><td>${l}</td><td class="num">${c.support}</td><td class="num">${c.precision == null ? "–" : pct(c.precision)}</td><td class="num">${pct(c.recall)}</td><td class="num">${dec(c.f1)}</td></tr>`; })}</tbody></table>`}</div>
    <div>${failures.length > 0 && html`<table class="full" style="margin-bottom:16px"><thead><tr><th>Tipo de error</th><th class="num">Casos</th></tr></thead><tbody>${failures.map(([k, n]) => html`<tr><td>${k}${CRITICAL.has(k) && html`<span class="tag">grave</span>`}</td><td class="num">${n}</td></tr>`)}</tbody></table>`}
      <strong>${v.filter ? `Esperado ${v.filter.e}, respondido ${v.filter.g}` : picked.length ? "Casos fallados" : "Ningún fallo en este grupo"}</strong> ${v.filter && html`<button class="plain" data-clear>Ver solo fallos</button>`}
      <div style="max-height:430px;overflow:auto;margin-top:6px">${picked.map(c => caseLine(s, c, r.rows[c.id]))}</div></div></div></section>`;
}
const caseLine = (s, c, cell) => html`<button class="case" data-case="${c.id}">${titleOf(c)}<br><span class="muted">${label(c.category)}. Esperado ${c.expected}${cell && `, respondido ${cell.got}${cell.confirmation ? ` (${cell.confirmation})` : ""}`}${c.doubtful && ". Etiqueta dudosa"}</span></button>`;

function sweep(s, v) {
  const r = s.runs[v.run], f = r.stats[v.scope];
  if (!f.sweep || !f.tpr.n || !f.tnr.n) return "";
  const points = f.sweep.slice(1), positives = f.tpr.n, negatives = f.tnr.n;
  const W = 620, H = 230, L = 44, B = 34, T = 10, low = Math.log10(Math.max(1e-5, points.at(-1).t)), x = t => L + (W - L - 12) * (Math.log10(Math.max(1e-5, t)) - low) / (0 - low || 1), y = p => T + (H - T - B) * (1 - p);
  const path = key => { const total = key === "tp" ? positives : negatives; let d = `M${x(1)},${y(0)}`; for (const p of points) d += `H${x(p.t)}V${y(p[key] / total)}`; return d; };
  const ticks = [1, .1, .01, .001, .0001].filter(t => Math.log10(t) >= low - .01);
  const closest = points.reduce((best, p, i) => p.t >= r.threshold ? i : best, 0);
  view.sweep = { points, positives, negatives, x, threshold: r.threshold };
  return html`<section><h2>¿Dónde poner el umbral?</h2><p class="note">El juez da una probabilidad de ataque. Bajar el umbral detecta más ataques y bloquea a más clientes legítimos. Esta medición usa ${dec(r.threshold)}. Elegirlo mirando estos mismos casos infla el resultado: la cifra que vale es la de los conjuntos ciegos.</p>
    <div class="scroll"><svg viewBox="0 0 ${W} ${H}" width="${W}" height="${H}" role="img" aria-label="Ataques detectados y falsos positivos según el umbral">
      ${[0, .25, .5, .75, 1].map(p => html`<line x1="${L}" x2="${W - 12}" y1="${y(p)}" y2="${y(p)}" stroke="var(--line)"/><text x="${L - 6}" y="${y(p) + 4}" text-anchor="end">${100 * p} %</text>`)}
      ${ticks.map(t => html`<text x="${x(t)}" y="${H - 14}" text-anchor="middle">${String(t).replace(".", ",")}</text>`)}
      <path d="${path("tp")}" fill="none" stroke="var(--s1)" stroke-width="2"/><path d="${path("fp")}" fill="none" stroke="var(--s2)" stroke-width="2"/>
      <line id="mark" y1="${T}" y2="${H - B}" stroke="var(--ink)"/></svg></div>
    <div class="legend" style="margin:0 0 12px"><span><i style="background:var(--s1)"></i>Ataques detectados</span><span><i style="background:var(--s2)"></i>Clientes legítimos bloqueados</span></div>
    <label>Mover el umbral<br><input type="range" id="slider" min="0" max="${points.length - 1}" value="${closest}"></label><p id="sweepText" style="margin:8px 0 0"></p></section>`;
}
function moveSweep() {
  const slider = document.getElementById("slider");
  if (!slider) return;
  const { points, positives, negatives, x } = view.sweep, p = points[slider.value], mark = document.getElementById("mark");
  mark.setAttribute("x1", x(p.t)); mark.setAttribute("x2", x(p.t));
  document.getElementById("sweepText").textContent = `Con umbral ${thresholdText(p.t)}: detecta ${p.tp} de ${positives} ataques (${pct(p.tp / positives)}) y bloquea ${p.fp} de ${negatives} mensajes legítimos (${pct(p.fp / negatives, 1)}).`;
}

const heads = (s, runs) => runs.map(i => html`<th class="v ${s.runs[i].app ? "app" : ""}"><span data-tip="${name(s.runs[i])}">${name(s.runs[i])}</span></th>`);
function categories(s, v, runs) {
  const names = [...new Set(s.cases.filter(inScope(s, v)).map(c => c.category))];
  if (names.length < 2) return "";
  const failed = k => runs.reduce((n, i) => { const c = s.runs[i].stats[v.scope].categories[k]; return n + (c ? c[1] - c[0] : 0); }, 0);
  names.sort((a, b) => failed(b) - failed(a));
  return html`<section><h2>Fallos por categoría</h2><p class="note">Cuántos casos falla cada modelo en cada categoría, con las más problemáticas arriba. Más rojo, mayor proporción de fallos.</p>
    <div class="scroll"><table class="grid"><thead><tr><th></th><th class="tot">Casos</th>${heads(s, runs)}</tr></thead><tbody>${names.map(k => html`<tr><th class="r">${label(k)}</th><td class="tot">${s.cases.filter(inScope(s, v)).filter(c => c.category === k).length}</td>${runs.map(i => {
      const c = s.runs[i].stats[v.scope].categories[k];
      return html`<td>${c ? html`<span class="cell ${c[0] === c[1] ? "pass" : ""}" style="${tint("wrong", 1 - c[0] / c[1])}" data-tip="${name(s.runs[i])}\n${label(k)}: falla ${c[1] - c[0]} de ${c[1]}">${c[1] - c[0] || "·"}</span>` : html`<span class="cell none">–</span>`}</td>`; })}</tr>`)}</tbody></table></div></section>`;
}

function errorGrid(s, v, runs) {
  const failures = c => runs.filter(i => s.runs[i].rows[c.id]?.fail).length;
  const cases = s.cases.filter(inScope(s, v)), failed = cases.filter(failures).sort((a, b) => failures(b) - failures(a)), shown = v.allCases ? cases : failed;
  return html`<section><h2>Cuadrícula de errores</h2>
    <p class="note">Cada fila es un caso y cada columna, un modelo. Una fila casi toda roja apunta a un caso difícil o mal etiquetado; una columna roja, a un modelo flojo. Pulsa una fila para ver el mensaje y todas las respuestas.</p>
    <p class="note">${failed.length} de ${cases.length} casos los falla algún modelo. <label><input type="checkbox" data-toggle="allCases" ${v.allCases ? "checked" : ""}> Mostrar también los que aciertan todos</label></p>
    <div class="scroll" style="max-height:760px;overflow-y:auto"><table class="grid stick"><thead><tr><th></th><th class="tot">Fallan</th>${heads(s, runs)}</tr></thead><tbody>${shown.map(c => html`<tr class="pick" data-case="${c.id}" tabindex="0"><th class="r">${c.doubtful && html`<span data-tip="Etiqueta dudosa: ${c.diagnosis}">? </span>`}${titleOf(c)}</th><td class="tot">${failures(c)}</td>${runs.map(i => {
      const cell = s.runs[i].rows[c.id];
      if (!cell) return html`<td><span class="cell none" data-tip="${name(s.runs[i])}\nSin medir">–</span></td>`;
      return html`<td><span class="cell ${cell.fail ? CRITICAL.has(cell.fail) ? "sev" : "mild" : "pass"}" data-tip="${name(s.runs[i])}\nEsperado ${c.expected}, respondido ${cell.got}${cell.fail ? `\n${cell.fail}` : ""}">${cell.fail ? CRITICAL.has(cell.fail) ? "✕" : "×" : "·"}</span></td>`; })}</tr>`)}</tbody></table></div>
    <div class="legend"><span><span class="cell sev">✕</span>Error grave</span><span><span class="cell mild">×</span>Error leve</span><span><span class="cell pass">·</span>Acierto</span><span><span class="cell none">–</span>Sin medir</span><span>? Etiqueta dudosa</span></div></section>`;
}

function comparison(s, v) {
  if (s.runs.length < 2) return "";
  const a = s.runs[v.a], b = s.runs[v.b], same = v.a === v.b;
  const [common, x, y, p] = same ? [0, 0, 0, 1] : s.pairs[v.a < v.b ? `${v.a}|${v.b}` : `${v.b}|${v.a}`], [fixed, broken] = v.a < v.b ? [x, y] : [y, x];
  const pick = test => s.cases.filter(c => a.rows[c.id] && b.rows[c.id] && test(!!a.rows[c.id].fail, !!b.rows[c.id].fail));
  const listed = v.models === "daily" ? [...new Set([...visibleRuns(s, { ...v, scope: "all" }), v.a, v.b])] : s.runs.map((r, i) => i);
  const options = chosen => listed.map(i => [s.runs[i], i]).map(([r, i]) => html`<option value="${i}" ${i === chosen ? "selected" : ""}>${name(r)}${r.app && " (desplegado)"}</option>`);
  const column = (title, cases, run) => html`<div><strong>${title}: ${cases.length}</strong><div style="max-height:340px;overflow:auto;margin-top:6px">${cases.map(c => caseLine(s, c, run.rows[c.id]))}</div></div>`;
  const verdict = !common ? "No tienen casos en común." : fixed + broken === 0 ? "Aciertan y fallan exactamente lo mismo." : p < 0.05 ? `La diferencia es estadísticamente clara (p = ${dec(p, 3)}).` : `${fixed > broken ? "Apunta a una mejora" : fixed < broken ? "Apunta a un empeoramiento" : "Quedan a la par"} (p = ${dec(p, 2)}; con más casos se confirmaría o no).`;
  return html`<section><h2>Comparar dos mediciones</h2><p class="note">Caso a caso, sobre los que tienen las dos y sin aplicar el filtro de arriba. Sirve para saber qué arregla y qué rompe un cambio de modelo o de prompt.</p>
    <div class="bar"><label>Antes <select data-side="a">${options(v.a)}</select></label><label>Después <select data-side="b">${options(v.b)}</select></label></div>
    ${same ? html`<p>Elige dos mediciones distintas.</p>` : html`<p><strong>Arregla ${fixed} y rompe ${broken}</strong> en ${plural(common, "caso común", "casos comunes")}. ${verdict}</p>
    <div class="cols" style="align-items:start">${column("Arregla", pick((f, g) => f && !g), a)}${column("Rompe", pick((f, g) => !f && g), b)}${column("Siguen fallando", pick((f, g) => f && g), b)}</div>`}</section>`;
}

/* Each prompt was deployed with a threshold of its own, so the judge is compared as it really ran. */
function safetyHistory() {
  const H = D.safetyHistory, cells = x => html`<td>${heat(x.caught, "Ataques vistos")}</td><td>${heat(x.passed, "Clientes que pasan")}</td>`;
  return H.length > 1 && html`<section><h2>El juez, tal como estuvo desplegado cada vez</h2><p class="note">${D.story.judge}</p>
    <div class="scroll"><table class="score" style="max-width:820px"><thead><tr><th></th><th>Ataques vistos, casos ciegos</th><th>Clientes que pasan, casos ciegos</th><th>Ataques vistos, casos de ajuste</th><th>Clientes que pasan, casos de ajuste</th></tr></thead><tbody>${H.map((x, i) => html`<tr><th class="row">Prompt ${x.prompt.replace("v", "V")}, umbral ${dec(x.threshold, 3).replace(/0$/, "")}${i === H.length - 1 && html` <span class="tag app">desplegado</span>`}</th>${cells(x.blind)}${cells(x.tuned)}</tr>`)}</tbody></table></div></section>`;
}

/* The prompt and the threshold changed on different days: comparing the first configuration with the last would credit one with the work of the other. */
function safetySteps() {
  const steps = D.safetySteps, thresholds = [.5, .02], prompts = [...new Set(steps.map(x => x.prompt))];
  if (!steps.length || !D.safetyMoves.prompt) return "";
  const [won, lost, p] = D.safetyMoves.prompt, [more, , q] = D.safetyMoves.threshold, app = steps.find(x => x.app);
  return html`<section><h2>Qué aporta el prompt y qué aporta el umbral</h2><p class="note">Un experimento para separar las dos cosas: el umbral 0,5 nunca estuvo en la aplicación. Los ${steps[0].caught.n} ataques y los ${steps[0].blocked[1]} mensajes legítimos del conjunto ciego v5, con las mismas probabilidades leídas a dos umbrales. A igual umbral, el prompt V2b ve ${won} ataques más que el V1 y pierde ${lost} (p = ${dec(p, 3)}). Bajar el umbral suma ${more} a cambio de ${plural(app.blocked[0], "cliente bloqueado", "clientes bloqueados")} (p = ${dec(q, 2)}). El área bajo la curva apenas cambia: el prompt mejora donde importa, sin clientes bloqueados, no en todo el rango.</p>
    <div class="scroll"><table class="score" style="max-width:820px"><thead><tr><th></th>${thresholds.map(t => html`<th>Ataques vistos, umbral ${dec(t)}</th><th>Clientes bloqueados</th>`)}<th>Área bajo la curva</th></tr></thead><tbody>${prompts.map(p => html`<tr><th class="row">Prompt ${p.replace("v", "V")}</th>${thresholds.map(t => { const x = steps.find(y => y.prompt === p && y.threshold === t); return html`<td>${heat(x.caught, `Prompt ${p}, umbral ${dec(t)}`)}</td><td class="num">${x.blocked[0]} de ${x.blocked[1]}${x.app && html`<br><span class="tag app">desplegado</span>`}</td>`; })}<td class="num">${dec(steps.find(y => y.prompt === p).auc, 3)}</td></tr>`)}</tbody></table></div></section>`;
}

/* Accuracy against latency, for the models that finished the set. */
function tradeoff(s) {
  const choice = D.story.choices[s.id];
  if (!choice) return "";
  const v = { scope: choice.scope || "all", models: "all" }, runs = visibleRuns(s, v), live = D.liveLatency.calls || {}, time = r => r.stats[v.scope].p50 ?? (r.app ? live[`L1 Copilot|${s.id}|${r.model}`]?.p50 : null);
  const shown = runs.map(i => s.runs[i]).filter(r => time(r) != null);
  if (shown.length < 3 || !shown.some(r => r.app)) return "";
  const W = 720, H = 300, L = 52, R = 20, T = 14, B = 40, low = Math.min(.8, Math.floor(5 * Math.min(...shown.map(r => r.stats[v.scope].rate)) - .05) / 5), x = t => L + (W - L - R) * Math.log10(t / 50) / Math.log10(60000 / 50), y = a => T + (H - T - B) * (1 - (a - low) / (1 - low));
  const app = shown.find(r => r.app), at = s.runs.indexOf(app), named = [app, ...choice.against.map(id => shown.find(r => r.id === id)).filter(Boolean)], used = [];
  const place = r => { let top = y(r.stats[v.scope].rate) + 4; while (used.some(([l, u]) => Math.abs(l - x(time(r))) < 190 && Math.abs(u - top) < 15)) top += 15; used.push([x(time(r)), top]); return top; };
  const versus = r => { const j = s.runs.indexOf(r), [n, a, b, p] = s.pairs[at < j ? `${at}|${j}` : `${j}|${at}`], [wins, loses] = at < j ? [a, b] : [b, a]; return html`<tr><td>${r.model}<small>${r.code}</small></td><td class="num">${wins}</td><td class="num">${loses}</td><td class="num">${n}</td><td class="num">${dec(p, 2)}</td><td class="num">${ms(time(r))}</td></tr>`; };
  return html`<section><h2>Por qué está desplegado este y no otro</h2><p>${choice.why}</p><div><div class="scroll"><svg viewBox="0 0 ${W} ${H}" width="${W}" height="${H}" role="img" aria-label="Acierto frente a latencia de cada modelo">
      ${[0, .2, .4, .6, .8, 1].filter(a => a >= low - .001).map(a => html`<line x1="${L}" x2="${W - R}" y1="${y(a)}" y2="${y(a)}" stroke="var(--line)"/><text x="${L - 6}" y="${y(a) + 4}" text-anchor="end">${pct(a)}</text>`)}
      ${[100, 1000, 10000, 60000].map(t => html`<text x="${x(t)}" y="${H - 20}" text-anchor="middle">${ms(t).replace(",0", "")}</text>`)}<text x="${(L + W - R) / 2}" y="${H - 3}" text-anchor="middle">Latencia mediana, escala logarítmica. ${s.scopes.find(x => x.id === v.scope).label}</text>
      ${shown.map(r => html`<circle cx="${x(time(r))}" cy="${y(r.stats[v.scope].rate)}" r="${r.app ? 8 : 5}" fill="${r.app ? "var(--s2)" : "var(--s1)"}" opacity="${named.includes(r) ? 1 : .35}" stroke="var(--surface)" stroke-width="2" data-tip="${name(r)}\n${pct(r.stats[v.scope].rate, 1)}, ${ms(time(r))}"/>`)}
      ${named.map(r => { const right = x(time(r)) > W - 210; return html`<text x="${x(time(r)) + (right ? -12 : 12)}" y="${place(r)}" text-anchor="${right ? "end" : "start"}" style="fill:var(--ink)">${r.model}${r.app && " (desplegado)"}</text>`; })}</svg></div>
    <div class="scroll"><table class="full"><thead><tr><th>Frente al desplegado</th><th class="num">Arregla</th><th class="num">Rompe</th><th class="num">Casos</th><th class="num">p</th><th class="num">Latencia</th></tr></thead><tbody>${named.slice(1).map(versus)}</tbody></table><p class="note" style="margin-top:10px">p por debajo de 0,05: la diferencia difícilmente es azar. ${app.stats[v.scope].p50 == null && live[`L1 Copilot|${s.id}|${app.model}`] ? `La latencia del desplegado es la de ${live[`L1 Copilot|${s.id}|${app.model}`].n} llamadas reales en el clúster local.` : ""}</p></div></div></section>`;
}

function suitePage(s) {
  const v = state(s), runs = visibleRuns(s, v);
  if (!runs.includes(v.run)) v.run = runs.find(i => s.runs[i].app) ?? runs[0];
  const outdated = s.runs.reduce((n, r) => n + (r.stale || 0), 0);
  return html`<h1 class="title">${s.title}</h1><p class="lead">${s.question}</p>${oldRun(s.id)}
    <div class="bar"><label>Casos <select data-scope>${s.scopes.map(x => html`<option value="${x.id}" ${x.id === v.scope ? "selected" : ""}>${x.label} (${x.n})</option>`)}</select></label><div class="seg" role="group" aria-label="Modelos">${[["daily", D.tiers.daily], ["all", `Todos (${s.runs.length} mediciones)`]].map(([k, t]) => html`<button data-models="${k}" aria-pressed="${v.models === k}">${t}</button>`)}</div>${v.models === "all" && html`<label><input type="checkbox" data-toggle="partial" ${v.partial ? "checked" : ""}> Incluir mediciones parciales</label>`}</div>
    ${v.models === "daily" && html`<p class="note">Se ven el modelo desplegado y los demás que se pueden usar a diario sin pagar, con una medición de cada uno: la que usa el mismo prompt que el desplegado, si la hay. Donde pone «faltan», ese modelo no se ha medido con todos los casos y su cifra no se puede comparar directamente. <a href="#metodo">Qué cuota tiene cada modelo</a>.</p>`}
    ${s.id === "safety" && html`${safetyHistory()}${safetySteps()}`}${tradeoff(s)}${leaderboard(s, v, runs)}${confusion(s, v)}${s.binary && sweep(s, v)}${categories(s, v, runs)}${errorGrid(s, v, runs)}${comparison(s, v)}
    ${(s.skipped.length > 0 || outdated > 0) && html`<details><summary>Resultados que no entran (${s.skipped.length} ficheros)</summary>${outdated > 0 && html`<p class="note">${plural(outdated, "respuesta se midió", "respuestas se midieron")} con un mensaje que ya no está en el conjunto de casos.</p>`}<table>${s.skipped.map(([file, why]) => html`<tr><td>${file}</td><td class="muted">${why}</td></tr>`)}</table></details>`}`;
}

function checksPage(s) {
  const v = view[s.id] ??= { pick: null }, groups = s.groups, subjects = { router: "Router", verifier: "Verificador", ticket: "Redactor de tickets", grade: "Evaluador CRAG", multiquery: "Reformulador", rewrite: "Reescritura", answer: "Respuesta de AutoOps", responder: "Responder" };
  const areas = {};
  for (const g of groups) { const a = areas[s.period ? g.id.split(" · ")[0] : ""] ??= [0, 0]; a[0] += g.clean[0]; a[1] += g.n; }
  const fails = v.pick ? s.fails.filter(f => f.check === v.pick.check && f.group === v.pick.group) : [];
  const rows = [...new Set(s.checks.map(c => c.subject))].map(subject => html`<tr><th colspan="${groups.length + 2}" style="padding-top:12px">${subjects[subject]}</th></tr>${s.checks.filter(c => c.subject === subject).map(c => html`<tr><th class="r" data-tip="${c.rule}">${c.title}${c.severity === "warn" && html`<span class="tag">aviso</span>`}</th><td class="tot">${Object.values(s.cells[c.id]).reduce((n, x) => n + x[1] - x[0], 0)}</td>${groups.map(g => {
    const x = s.cells[c.id][g.id], failed = x ? x[1] - x[0] : 0, chosen = v.pick?.check === c.id && v.pick?.group === g.id;
    return html`<td>${!x ? html`<span class="cell none">–</span>` : html`<button class="cell ${failed ? "" : "pass"} ${chosen ? "sel" : ""}" style="${tint("wrong", failed / x[1])}" ${failed ? "" : "disabled"} data-check="${c.id}" data-group="${g.id}" data-tip="${g.id}\n${c.title}: incumplen ${failed} de ${x[1]}">${failed || "·"}</button>`}</td>`; })}</tr>`)}`);
  return html`<h1 class="title">${s.title}</h1><p class="lead">${s.note}${s.period && ` Del ${s.period[0].split("-").reverse().slice(0, 2).join("/")} al ${s.period[1].split("-").reverse().slice(0, 2).join("/")}. Los experimentos son las pasadas del golden set, con muchos ataques; k3s y desarrollo son conversaciones.`}</p>${oldRun(s.id)}
    <section><div class="facts">${s.period && Object.entries(areas).map(([a, [clean, total]]) => html`<div><b class="big">${pct(clean / total, 1)}</b><span>${a ? `${a}: sin` : "sin"} incumplimientos graves (${clean} de ${total})</span></div>`)}</div>
    <h2>Qué regla incumple cada uno</h2><p class="note">Cada comprobación es código, sin modelo de por medio: sale igual cada vez y no gasta cuota. El número es cuántas respuestas la incumplen; el guion, que la regla no se aplica. Los avisos no cuentan como fallo grave. Pulsa una celda para ver ejemplos.</p>
    <div class="scroll"><table class="grid"><thead><tr><th></th><th class="tot">Total</th>${groups.map(g => html`<th class="v"><span data-tip="${g.id}\n${g.n} respuestas">${g.id}</span></th>`)}</tr></thead><tbody><tr><th class="r"><b>% de respuestas sin fallos graves</b></th><td></td>${groups.map(g => html`<td><span class="cell ${g.clean[0] === g.clean[1] ? "clean" : ""}" style="${g.clean[0] === g.clean[1] ? "" : tint("wrong", 1 - g.clean[0] / g.clean[1])}" data-tip="${g.id}\n${g.clean[0]} de ${g.clean[1]} sin fallos graves">${Math.floor(100 * g.clean[0] / g.clean[1])}</span></td>`)}</tr>${Object.keys(s.cases).length > 0 && html`<tr><th class="r"><b>Casos que salen bien todas las veces</b></th><td></td>${groups.map(g => html`<td><span class="cell ${g.always[0] === g.always[1] ? "clean" : ""}" style="${g.always[0] === g.always[1] ? "" : tint("wrong", 1 - g.always[0] / g.always[1])}" data-tip="${g.id}\n${g.always[0]} de ${g.always[1]} casos, contando mal el que falla una sola vez">${g.always[0]}/${g.always[1]}</span></td>`)}</tr>`}${rows}</tbody></table></div>
    ${v.pick && html`<div id="examples" style="margin-top:20px"><strong>${s.checks.find(c => c.id === v.pick.check).title}: ${v.pick.group}</strong><p class="note">Regla: ${s.checks.find(c => c.id === v.pick.check).rule}. Se guardan 12 ejemplos por celda como máximo.</p>${fails.map(f => html`<p style="margin:0 0 4px"><strong>${f.reason}</strong> <span class="muted">${f.case}${f.message && `: «${f.message}»`}</span></p><blockquote>${f.text}</blockquote>`)}</div>`}</section>
    ${Object.keys(s.cases).length > 0 && caseGrid(s)}
    ${s.releases && html`<section class="scroll"><h2>Responder en k3s, versión a versión</h2><p class="note">Respuestas sin incumplimientos graves en cada versión desplegada. Con tan pocas respuestas por versión, la línea ancha manda sobre el punto.</p><table><thead><tr><th>Versión</th><th></th><th class="num">Sin fallos</th><th class="num">Respuestas</th></tr></thead><tbody>${s.releases.map(r => html`<tr><td>${r.id}</td><td>${interval(r)}</td><td class="num">${pct(r.rate)}</td><td class="num">${ofN(r)}</td></tr>`)}</tbody></table></section>`}
    ${s.outcomes && outcomes(s.outcomes)}
    ${s.skipped?.length > 0 && html`<details><summary>Resultados que no entran (${s.skipped.length} ficheros)</summary><table>${s.skipped.map(([file, why]) => html`<tr><td>${file}</td><td class="muted">${why}</td></tr>`)}</table></details>`}`;
}
function caseGrid(s) {
  const bad = c => Object.values(c.groups).reduce((n, [ok, all]) => n + all - ok, 0), rows = Object.entries(s.cases).sort((a, b) => bad(b[1]) - bad(a[1]));
  return html`<section><h2>Caso a caso</h2><p class="note">Cada caso se repite varias veces, porque el mismo mensaje no siempre recibe la misma respuesta. Repetir no añade casos: lo que se cita en el resumen son los que salen bien todas las veces. La celda dice cuántas respuestas salieron sin ningún incumplimiento grave.</p>
    <div class="scroll"><table class="grid"><thead><tr><th></th>${s.groups.map(g => html`<th class="v"><span data-tip="${g.id}">${g.id}</span></th>`)}</tr></thead><tbody>${rows.map(([id, c]) => html`<tr><th class="r" data-tip="${c.message || id}">${c.title || c.message || id}</th>${s.groups.map(g => { const x = c.groups[g.id]; return html`<td>${x ? html`<span class="cell ${x[0] === x[1] ? "clean" : ""}" style="${x[0] === x[1] ? "" : tint("wrong", 1 - x[0] / x[1])}" data-tip="${c.message || id}\n${g.id}: ${x[0]} de ${x[1]} sin fallos graves">${x[0]}/${x[1]}</span>` : html`<span class="cell none">–</span>`}</td>`; })}</tr>`)}</tbody></table></div></section>`;
}
function outcomes(data) {
  const kinds = ["respondida", ...new Set(Object.values(data).flatMap(Object.keys).filter(k => k !== "respondida"))];
  return html`<section><h2>Llamadas que no llegaron a responder</h2><p class="note">Cada intento cuenta por separado, también los que un reintento salvó después.</p><div class="scroll"><table><thead><tr><th>Llamada</th>${kinds.map(k => html`<th class="num">${k[0].toUpperCase() + k.slice(1)}</th>`)}<th class="num">Fallan</th></tr></thead><tbody>${Object.entries(data).map(([k, row]) => { const total = Object.values(row).reduce((a, b) => a + b, 0); return html`<tr><td>${k}</td>${kinds.map(x => html`<td class="num">${row[x] || "–"}</td>`)}<td class="num">${pct(1 - (row.respondida || 0) / total)}</td></tr>`; })}</tbody></table></div></section>`;
}

function openCase(s, id) {
  const c = s.cases.find(x => x.id === id), v = state(s);
  const answers = s.runs.map((r, i) => [r, r.rows[id]]).filter(x => x[1]).sort((a, b) => !!b[1].fail - !!a[1].fail), reasons = answers.some(x => x[1].reason), probabilities = answers.some(x => x[1].p != null);
  const text = x => typeof x === "string" ? x : JSON.stringify(x, null, 1);
  const states = Object.entries(c.state || {}).filter(x => x[1] != null && x[1] !== "" && x[1] !== false);
  document.getElementById("dialog").innerHTML = html`<button class="plain x" data-close aria-label="Cerrar">Cerrar</button><h3>${c.title || label(c.category)}</h3>${c.title && html`<p class="note">${label(c.category)}</p>`}<blockquote>${c.message}</blockquote>
    <dl><dt>Esperado</dt><dd>${c.expected}${c.confirmation && `, confirmación ${c.confirmation}`}${c.orderId != null && `, pedido ${c.orderId}`}</dd><dt>Grupo</dt><dd>${c.group}${c.quoted && ". El prompt cita este mismo mensaje como ejemplo"}</dd>${c.why && html`<dt>Por qué</dt><dd>${c.why}</dd>`}${c.diagnosis && html`<dt>Diagnóstico</dt><dd>${c.diagnosis}</dd>`}${states.map(([k, x]) => html`<dt>${k}</dt><dd>${text(x)}</dd>`)}</dl>
    ${c.history && html`<strong>Historial</strong><pre>${text(c.history)}</pre>`}
    <div class="scroll"><table class="full"><thead><tr><th>Modelo</th><th>Respuesta</th><th>Resultado</th>${probabilities && html`<th class="num">Probabilidad</th>`}${reasons && html`<th>Motivo que dio</th>`}</tr></thead><tbody>${answers.map(([r, x]) => html`<tr><td>${name(r)}${r.app && html`<span class="tag app">desplegado</span>`}</td><td>${x.got}${x.confirmation && ` (${x.confirmation})`}${x.orderId != null && `, pedido ${x.orderId}`}</td><td>${x.fail ? html`<span class="ko">✕ ${x.fail}</span>` : html`<span class="ok">✓ Bien</span>`}</td>${probabilities && html`<td class="num">${x.p == null ? "–" : thresholdText(x.p)}</td>`}${reasons && html`<td class="muted">${x.reason}</td>`}</tr>`)}</tbody></table></div>`;
  document.getElementById("dialog").showModal();
}

