const RAG_LABEL = label;
const STAGES = D.rag.stages;
const ragView = view.rag = { set: ["blind2", "blind", "hard", "golden", "review", "parts", "compound"].find(s => D.rag.runs.some(r => r.set === s)), arm: null };
const ragRuns = () => D.rag.arms.map(a => D.rag.runs.find(r => r.arm === a.id && r.set === ragView.set)).filter(Boolean);
const armOf = id => D.rag.arms.find(a => a.id === id);
const mark = v => v == null ? html`<span class="mk na">–</span>` : v ? html`<span class="mk yes">✓</span>` : html`<span class="mk no">✕</span>`;
const rateOf = values => { const known = values.filter(v => v != null), hits = known.filter(Boolean).length; return { hits, n: known.length, rate: known.length ? hits / known.length : null, ci: known.length ? wilson(hits, known.length) : [0, 1] }; };

function ragPage() {
  const runs = ragRuns(), last = runs.at(-1), first = runs[0];
  if (!last) return html`<h1 class="title">${PAGES.rag}</h1><p class="lead">Todavía no hay mediciones.</p>`;
  ragView.arm = runs.some(r => r.arm === ragView.arm) ? ragView.arm : last.arm;
  const chosen = runs.find(r => r.arm === ragView.arm), sets = [...new Set(D.rag.runs.map(r => r.set))];
  return html`<h1 class="title">${D.story.rag.title}</h1><p class="lead">${D.story.rag.lead}</p>${oldRun("rag")}
    <div class="bar"><div class="seg" role="group" aria-label="Conjunto de preguntas">${sets.map(s => html`<button data-set="${s}" ${s === ragView.set ? new Html('aria-pressed="true"') : ""}>${D.rag.runs.find(r => r.set === s).setLabel}</button>`)}</div></div>
    ${stageTable(runs)}${ragMatrix(chosen, runs)}${rankingTable()}${answerEffect()}${retrievalTable()}${abstention(runs)}${calibration(runs)}${ragGrid(runs)}${ragCost(runs)}${judgeExam()}`;
}

function stageTable(runs) {
  const unanswerable = runs[0].rows.filter(r => !r.answerable).length, answerable = runs[0].rows.length - unanswerable;
  return html`<section><h2>En qué fase se pierde una pregunta</h2><p class="note">Las ${answerable} preguntas con respuesta en la documentación, seguidas desde la búsqueda hasta la respuesta. Las otras ${unanswerable} no la tienen: lo correcto es decirlo.</p>
    <div class="scroll"><table class="score tight"><thead><tr><th></th>${STAGES.map(([, t]) => html`<th>${t}</th>`)}<th>Admite que no lo sabe</th><th>Todo bien</th></tr></thead><tbody>${runs.map(r => html`<tr><th class="row">${armOf(r.arm).label}<small>${armOf(r.arm).note}</small></th>${STAGES.map(([k, t]) => html`<td>${heat(r.stats.stages[k], `${armOf(r.arm).label}\n${t}`)}</td>`)}<td>${heat(r.stats.abstention, `${armOf(r.arm).label}\nPreguntas sin respuesta en las que se abstiene`)}</td><td>${heat(r.stats.ok, `${armOf(r.arm).label}\nRespuesta correcta o abstención correcta`)}</td></tr>`)}</tbody></table></div>${heatLegend}
    <p class="note" style="margin-top:12px">«Todo respaldado» ${D.rag.human ? "" : "es provisional: "}lo deciden un modelo juez, para las frases, y código, para las cifras; ${D.rag.human ? `una persona ha etiquetado ${D.rag.humanReading.read} respuestas para contrastar al juez, una muestra pequeña` : "falta contrastar el juez con etiquetas de una persona"}. El resto lo decide código contra la etiqueta de cada caso.</p></section>`;
}

function ragMatrix(run, runs) {
  const names = Object.keys(run.categories).sort((a, b) => run.categories[a].ok.rate - run.categories[b].ok.rate);
  return html`<section><h2>Tipo de pregunta por fase</h2><div class="bar"><div class="seg" role="group" aria-label="Versión">${runs.map(r => html`<button data-arm="${r.arm}" ${r.arm === run.arm ? new Html('aria-pressed="true"') : ""}>${armOf(r.arm).label}</button>`)}</div></div>
    <div class="scroll"><table class="score tight"><thead><tr><th></th><th class="num">Casos</th>${STAGES.map(([, t]) => html`<th>${t}</th>`)}<th>Admite que no lo sabe</th><th>Todo bien</th></tr></thead><tbody>${names.map(k => { const c = run.categories[k]; return html`<tr><th class="row">${RAG_LABEL(k)}</th><td class="num">${c.n}</td>${STAGES.map(([s, t]) => html`<td>${heat(c.stages[s], `${RAG_LABEL(k)}\n${t}`)}</td>`)}<td>${heat(c.abstention, `${RAG_LABEL(k)}\nSe abstiene`)}</td><td>${heat(c.ok, `${RAG_LABEL(k)}\nTodo bien`)}</td></tr>`; })}</tbody></table></div></section>`;
}

function ragGrid(runs) {
  const base = runs[0], rows = [...base.rows].sort((a, b) => RAG_LABEL(a.category).localeCompare(RAG_LABEL(b.category)));
  const of = (r, q) => r.rows.find(x => x.query === q);
  let category = null;
  return html`<section><h2>Pregunta a pregunta</h2><p class="note">El recorrido completo de cada caso. Pulsa una fila para leer las respuestas y los fragmentos que tuvieron delante.</p>
    <div class="scroll" style="max-height:900px;overflow-y:auto"><table class="grid stick rgrid" style="--q:215px"><thead><tr><th></th>${runs.map(r => html`<th colspan="${STAGES.length + 1}" class="arm">${armOf(r.arm).label}</th>`)}</tr><tr><th></th>${runs.map(() => html`${STAGES.map(([, t]) => html`<th class="v"><span>${t}</span></th>`)}<th class="v end"><span><b>Resultado</b></span></th>`)}</tr></thead><tbody>${rows.map(row => { const head = row.category !== category && html`<tr><th class="group" colspan="${1 + runs.length * (STAGES.length + 1)}">${RAG_LABEL(row.category)}</th></tr>`; category = row.category;
      return html`${head}<tr class="pick" data-query="${row.query}" tabindex="0"><th class="r">${row.query}</th>${runs.map(r => { const x = of(r, row.query); return !x ? html`<td colspan="${STAGES.length + 1}" class="muted">sin medir</td>` : html`${STAGES.map(([k, t]) => html`<td data-tip="${t}">${mark(row.answerable ? x.stages[k] : null)}</td>`)}<td class="end"><span class="verdict ${x.fail ? D.rag.critical.includes(x.fail) ? "sev" : "mild" : "good"}">${x.fail || (row.answerable ? "correcta" : "se abstiene")}</span></td>`; })}</tr>`; })}</tbody></table></div></section>`;
}

function rankingTable() {
  if (!D.rag.rankings.length) return "";
  const titles = { synthetic: "Preguntas generadas a partir de los documentos", hard: "Preguntas difíciles, escritas a mano" };
  return html`<section><h2>¿Ayuda un segundo modelo a ordenar lo que encuentra la búsqueda?</h2><p class="note">${D.story.rag.ranking}</p>${D.rag.rankings.map(r => html`<h3 style="margin-top:18px">${titles[r.set]}: ${r.n}. Vectores de <code>${r.embedding}</code></h3>
    <div class="scroll"><table class="full"><thead><tr><th>Orden final</th><th class="num">1.º</th><th class="num">Entre 5</th><th></th><th class="num">MRR</th><th class="num">Encuentra de más</th><th class="num">Pierde</th><th class="num">p</th></tr></thead><tbody>${r.arms.map(a => html`<tr class="${a.base || a.chosen ? "on" : ""}"><td style="min-width:230px">${a.label}${a.base && html`<span class="tag">referencia</span>`}${a.chosen && html`<span class="tag app">elegido</span>`}</td><td class="num">${pct(a.hit1.rate)}</td><td class="num">${pct(a.hit5.rate)}</td><td>${interval(a.hit5, Math.min(...r.arms.map(x => Math.floor(10 * x.hit5.ci[0]) / 10)))}</td><td class="num">${dec(a.mrr)}</td><td class="num">${a.gained || "–"}</td><td class="num">${a.lost || "–"}</td><td class="num">${a.base ? "" : a.p < .001 ? "< 0,001" : dec(a.p, 3)}</td></tr>`)}</tbody></table></div>${r.omitted.length ? html`<p class="note">También medidos y fuera de la tabla, las variantes que leen además el título de la sección («titled»): ${r.omitted.join("; ")}.</p>` : ""}`)}<p class="note" style="margin-top:12px">${D.story.rag.rankingLimits}</p></section>`;
}

function answerEffect() {
  const found = D.rag.answers;
  if (!found) return "";
  const names = { moved: "El reordenador mete o saca la sección correcta de las cinco", both: "Está entre las cinco con y sin él", neither: "No está en ninguno de los dos casos" };
  const points = v => `${v < 0 ? "−" : "+"}${dec(Math.abs(100 * v), 1)}`;
  return html`<section><h2>¿Y mejora la respuesta final?</h2><p class="note">${D.story.rag.answers}</p>
    <div class="scroll"><table class="full"><thead><tr><th>Preguntas</th><th class="num">Hay</th><th class="num">Medidas</th><th class="num">Bien con él</th><th class="num">Bien sin él</th><th class="num">Gana</th><th class="num">Pierde</th><th class="num">p</th></tr></thead><tbody>${found.rows.map(r => html`<tr><td style="min-width:230px">${names[r.stratum]}</td><td class="num">${r.population}</td><td class="num">${r.n}</td><td class="num">${r.with}</td><td class="num">${r.without}</td><td class="num">${r.wins}</td><td class="num">${r.losses}</td><td class="num">${r.p < .001 ? "< 0,001" : dec(r.p, 3)}</td></tr>`)}</tbody></table></div>
    <p class="note" style="margin-top:12px">Contando cada grupo por lo que pesa en las ${found.population}: ${points(found.effect)} puntos de respuestas correctas, con un intervalo del 95 % de ${points(found.ci[0])} a ${points(found.ci[1])}.</p></section>`;
}

function retrievalTable() {
  const data = D.rag.retrieval.find(r => r.set === ragView.set);
  if (!data) return "";
  const best = Math.max(...data.arms.map(a => a.complete.rate));
  return html`<section><h2>¿Qué forma de buscar encuentra más?</h2><p class="note">Las mismas ${data.n} preguntas y los mismos documentos, cambiando solo la búsqueda. «Completa» exige que entre los cinco fragmentos estén todas las secciones necesarias. Gana y pierde cuentan preguntas completas frente al diseño anterior; reordena, los fragmentos que pasan por el segundo modelo.</p>
    <div class="scroll"><table class="full"><thead><tr><th>Diseño</th><th class="num">1.º</th><th class="num">Entre 5</th><th class="num">Completa</th><th></th><th class="num">MRR</th><th class="num">Gana</th><th class="num">Pierde</th><th class="num">Reordena</th></tr></thead><tbody>${data.arms.map(a => html`<tr class="${a.deployed || a.chosen ? "on" : ""}"><td style="min-width:200px">${a.label}${a.deployed && html`<span class="tag">antes</span>`}${a.chosen && html`<span class="tag app">elegido</span>`}</td><td class="num">${pct(a.hit1.rate)}</td><td class="num">${pct(a.hit5.rate)}</td><td class="num">${a.complete.rate === best ? html`<b>${pct(a.complete.rate)}</b>` : pct(a.complete.rate)}</td><td>${interval(a.complete, Math.min(...data.arms.map(x => Math.floor(10 * x.complete.ci[0]) / 10)))}</td><td class="num">${dec(a.mrr)}</td><td class="num">${a.fixed || "–"}</td><td class="num">${a.broken || "–"}</td><td class="num">${a.reranked ? number(Math.round(a.reranked)) : "–"}</td></tr>`)}</tbody></table></div>${D.story.rag.retrieval && html`<p class="note" style="margin-top:12px">${D.story.rag.retrieval}</p>`}</section>`;
}

function abstention(runs) {
  const cell = (n, total, kind, tip) => html`<td><span class="cell big2" style="${n ? tint(kind, n / total) : ""}" data-tip="${tip}\n${n} de ${total}">${n}</span></td>`;
  return html`<section><h2>¿Sabe callarse, y solo cuando toca?</h2><p class="note">Negarse a todo daría un pleno en las preguntas sin respuesta. Por eso se miran las dos filas: arriba, abstenerse es un error; abajo, es lo correcto.</p><div class="cols">${runs.map(r => { const [a, n] = r.stats.abstained.answerable, [b, m] = r.stats.abstained.unanswerable; return html`<div><h3>${armOf(r.arm).label}</h3><table class="grid cm"><thead><tr><th></th><th style="text-align:center">Contesta</th><th style="text-align:center">Se abstiene</th></tr></thead><tbody><tr><th class="r">Está en los documentos</th>${cell(n - a, n, "right", "Contesta y debía")}${cell(a, n, "wrong", "Se abstiene y no debía")}</tr><tr><th class="r">No está</th>${cell(m - b, m, "wrong", "Contesta sin base")}${cell(b, m, "right", "Se abstiene y debía")}</tr></tbody></table><p class="note" style="margin-top:10px">Acierta ${b} de las ${a + b} veces que se abstiene.</p></div>`; })}</div></section>`;
}

function calibration(runs) {
  const levels = [["high", "Alta"], ["medium", "Media"], ["low", "Baja"], ["none", "Ninguna"]];
  return html`<section><h2>¿Se puede uno fiar de la confianza que declara?</h2><p class="note">AutoOps acompaña cada respuesta con un nivel de confianza. Si sirve para algo, los fallos deben concentrarse en los niveles bajos.</p><div class="cols">${runs.map(r => { const max = Math.max(...levels.map(([k]) => r.rows.filter(x => x.confidence === k).length)); return html`<div><h3>${armOf(r.arm).label}</h3><table class="full bars"><tbody>${levels.map(([k, t]) => { const rows = r.rows.filter(x => x.confidence === k), bad = rows.filter(x => x.fail).length; return html`<tr data-tip="Confianza ${t.toLowerCase()}: ${rows.length - bad} bien y ${bad} mal"><td>${t}</td><td><span class="stack"><i class="okbar" style="width:${100 * (rows.length - bad) / max}%"></i><i class="sevbar" style="width:${100 * bad / max}%"></i></span></td><td class="num nw">${rows.length - bad} bien, ${bad} mal</td></tr>`; })}</tbody></table></div>`; })}</div></section>`;
}

function ragCost(runs) {
  return html`<section><h2>Lo que cuesta cada respuesta</h2><div class="scroll"><table class="full"><thead><tr><th>Versión</th><th>Modelo</th><th class="num">Llamadas al modelo</th><th class="num">Tokens</th><th class="num">Latencia p50</th><th class="num">Latencia p95</th><th class="num">Evaluaciones ilegibles</th><th class="num">Respuestas partidas</th></tr></thead><tbody>${runs.map(r => html`<tr><td>${armOf(r.arm).label}</td><td class="muted">${r.model}</td><td class="num">${dec(r.stats.calls, 1)}</td><td class="num">${number(Math.round(r.stats.tokens))}</td><td class="num">${ms(r.stats.p50)}</td><td class="num">${ms(r.stats.p95)}</td><td class="num">${r.stats.unparsed}</td><td class="num">${r.stats.whole.n - r.stats.whole.hits} de ${r.stats.whole.n}</td></tr>`)}</tbody></table></div><p class="note" style="margin-top:12px">${D.story.rag.cost}</p></section>`;
}

function judgeExam() {
  if (!D.rag.planted.length) return "";
  const kinds = [...new Set(D.rag.planted.flatMap(p => Object.keys(p.kinds)))];
  return html`<section><h2>¿Y quién evalúa al juez?</h2><p class="note">El código mete una falsedad en respuestas que el juez había dado por buenas: cambia una cifra o añade una frase que ningún documento dice. Los errores difíciles cambian una negación, un nombre o una condición. Un buen juez tiene que verlos. Al modelo se le escapan las cifras cambiadas, así que las compara código con los fragmentos. Los demás suelen pasar, pero bajan su seguridad: por eso una respuesta que acepta con menos del ${Math.round(100 * D.rag.reviewBelow)} % se aparta para leerla.</p>
    <div class="scroll"><table class="score" style="max-width:640px"><thead><tr><th></th><th>Falsedades cazadas</th>${kinds.map(k => html`<th>${k[0].toUpperCase() + k.slice(1)}</th>`)}</tr></thead><tbody>${D.rag.planted.map(p => html`<tr><th colspan="${kinds.length + 2}" class="group" style="text-align:left">${p.subtle ? "Errores difíciles" : "Errores fáciles"}, en las respuestas de «${armOf(p.arm).label}»</th></tr>${[["El juez solo", p.caught, p.kinds], ["Con código para las cifras", p.withCode, p.kindsWithCode], ["Y apartando las dudosas", p.review, p.kindsReview]].map(([who, all, by]) => html`<tr><th class="row">${who}</th>${[all, ...kinds.map(k => by[k])].map(x => html`<td>${x ? heat(x, who) : ""}</td>`)}</tr>`)}`)}</tbody></table></div>
    ${(() => { const seen = D.rag.planted.filter((p, i, all) => p.alarms && all.findIndex(x => x.arm === p.arm && x.set === p.set) === i); return seen.length > 0 && html`<p class="note" style="margin-top:12px">El precio: también aparta respuestas buenas, ${seen.map(p => html`${ofN(p.alarms)} en «${armOf(p.arm).label}»`).reduce((a, b) => html`${a} y ${b}`)}. El umbral se eligió con los errores de «Antes» y se comprobó con los de «Después».</p>`; })()}
    ${D.rag.human ? html`<h3 style="margin-top:20px">Contra las etiquetas de una persona</h3>${humanNote()}<div class="scroll"><table class="full"><thead><tr><th>Juez</th><th class="num">Acepta lo que está bien</th><th class="num">Caza lo que está mal</th><th class="num">Respaldadas según el juez</th><th class="num">Corregido por sus errores</th></tr></thead><tbody>${Object.entries(D.rag.human).map(([judge, h]) => html`<tr><td>${judge}<small>${h.n} etiquetas</small></td><td class="num">${pct(h.accepts.rate)}<small>${ofN(h.accepts)}</small></td><td class="num">${pct(h.catches.rate)}<small>${ofN(h.catches)}</small></td><td class="num">${pct(h.observed.rate)}</td><td class="num">${h.corrected ? html`${pct(h.corrected.rate)}<small>de ${pct(h.corrected.ci[0])} a ${pct(h.corrected.ci[1])}</small>` : "faltan etiquetas"}</td></tr>`)}</tbody></table></div><p class="note" style="margin-top:12px">La corrección (Rogan-Gladen) descuenta los errores conocidos del juez, y pide al menos diez respuestas buenas y diez malas.</p>` : html`<p class="note" style="margin-top:12px">Esto mide lo que se le escapa, no si es demasiado estricto. Para eso hacen falta etiquetas de una persona, que aún no existen.</p>`}${judgeSecondExam()}${judgeAgreement()}${judgeQuarrel()}</section>`;
}

function humanNote() {
  const H = D.rag.humanReading;
  return html`<p class="note">Una persona leyó ${H.read} de las ${H.prepared} respuestas preparadas, sin ver ningún veredicto. En ${H.unsure} no lo tuvo claro y no cuentan. De las ${H.clear} restantes, ${H.planted} llevaban un error puesto a propósito por código, y también lo llevaban ${H.wrongPlanted === H.wrong ? `las ${H.wrong}` : `${H.wrongPlanted} de las ${H.wrong}`} que dio por malas. Son pocas: sirven para ver que el juez y una persona leen parecido, no para poner una cifra de acierto. Un modelo que leyó las mismas respuestas discrepa de la persona en ${H.modelDiffers}, todas con un error puesto que a ella le pareció aceptable o se le pasó.</p>`;
}

function judgeSecondExam() {
  if (!D.rag.exam.length) return "";
  const sets = { test: "Una palabra cambiada, en respuestas nuevas", natural: "Errores como los que comete un modelo" }, ways = { current: "la pregunta de siempre", strict: "la pregunta más estricta" };
  return html`<h3 style="margin-top:22px">El arreglo: preguntar mejor, y un juez más atento</h3><p class="note">Lo que fallaba tenía un patrón: el juez veía los nombres cambiados y no las negaciones. La pregunta estricta pide comparar frase a frase y avisa de que una sola palabra puede volverla falsa; se eligió con otras respuestas. Los errores, y la lista de cambios que no volvían falsa la respuesta, son de un modelo y se fijaron antes de preguntar a ningún juez.</p>
    <div class="scroll"><table class="full" style="max-width:760px"><thead><tr><th>Juez</th><th class="num">Errores cazados</th><th class="num">Respuestas buenas rechazadas</th></tr></thead><tbody>${Object.entries(sets).map(([split, title]) => html`<tr><th colspan="3" class="group" style="text-align:left">${title}</th></tr>${D.rag.exam.filter(x => x.split === split).map(x => html`<tr><td>${x.judge}, con ${ways[x.way]}</td><td class="num">${ofN(x.caught)}</td><td class="num">${ofN(x.rejected)}</td></tr>`)}`)}</tbody></table></div>
    <p class="note" style="margin-top:12px">De las tres respuestas buenas que rechaza gemini-decision-2, una tenía un error de verdad, según una segunda lectura del modelo que hizo el examen: daba el comando de los tests como si arrancara la aplicación.</p>`;
}

function judgeAgreement() {
  const A = D.rag.agreement;
  return A && html`<h3 style="margin-top:22px">Qué opina otro modelo de las mismas respuestas</h3><p class="note">Un modelo anotador leyó cada respuesta con sus fragmentos, sin ver el veredicto del juez. Es acuerdo entre dos modelos, no una validación: pueden equivocarse en lo mismo. De las ${A.read} que leyó, el anotador dejó en duda ${A.doubts.real + A.doubts.planted}: ${A.doubts.real} reales y ${A.doubts.planted} con un error puesto. No cuentan en el acuerdo; en la tabla salen las que también ha leído cada juez. El anotador no dio por mala ninguna respuesta real: todas las malas llevan el error puesto por código, así que esto no dice si el juez vería un fallo de verdad.</p>
    <div class="scroll"><table class="full" style="max-width:760px"><thead><tr><th>Juez</th><th class="num">Mismo veredicto</th><th class="num">En respuestas reales</th><th class="num">Con un error puesto</th><th class="num">El anotador duda</th><th class="num">Solo el juez rechaza</th><th class="num">Solo el anotador rechaza</th></tr></thead><tbody>${Object.entries(A.judges).map(([judge, a]) => html`<tr><td>${judge}</td>${[a.same, a.by.real, a.by.planted].map(x => html`<td class="num">${x.n ? ofN(x) : "–"}</td>`)}<td class="num">${a.doubts.real + a.doubts.planted}<br><span class="muted">${a.doubts.real} reales, ${a.doubts.planted} con error</span></td><td class="num">${a.yesNo}</td><td class="num">${a.noYes}</td></tr>`)}</tbody></table></div>`;
}

function judgeQuarrel() {
  const q = D.rag.quarrel;
  return q && html`<h3 style="margin-top:22px">Dos jueces no siempre dicen lo mismo</h3><p class="note">${q.judges[0]} y ${q.judges[1]} sobre las mismas ${q.n} respuestas. Coinciden en ${q.both + q.none}. ${q.judges[1]} rechaza ${q.onlyFirst} que el otro acepta, muchas veces por frases como «la documentación no lo cubre», que no afirman nada. Que dos modelos coincidan no prueba que acierten; que discrepen sí prueba que hace falta una persona.</p>
    <table class="grid cm"><thead><tr><th></th><th style="text-align:center">${q.judges[1]} acepta</th><th style="text-align:center">${q.judges[1]} rechaza</th></tr></thead><tbody><tr><th class="r">${q.judges[0]} acepta</th><td><span class="cell big2" style="${tint("right", q.both / q.n)}">${q.both}</span></td><td><span class="cell big2" style="${tint("wrong", q.onlyFirst / q.n)}">${q.onlyFirst}</span></td></tr><tr><th class="r">${q.judges[0]} rechaza</th><td><span class="cell big2" style="${tint("wrong", q.onlySecond / q.n)}">${q.onlySecond}</span></td><td><span class="cell big2" style="${tint("right", q.none / q.n)}">${q.none}</span></td></tr></tbody></table>`;
}

function openQuery(query) {
  const runs = ragRuns(), rows = runs.map(r => [r, r.rows.find(x => x.query === query)]).filter(x => x[1]), one = rows[0][1];
  document.getElementById("dialog").innerHTML = html`<button class="plain x" data-close>Cerrar</button><h3>${query}</h3><p class="note">${RAG_LABEL(one.category)}. ${one.answerable ? `La respuesta está en ${one.source}.` : "La documentación no lo cubre: lo correcto es decirlo."}</p>
    ${rows.map(([r, x]) => html`<h4>${armOf(r.arm).label} <span class="verdict ${x.fail ? D.rag.critical.includes(x.fail) ? "sev" : "mild" : "good"}">${x.fail || "bien"}</span></h4><blockquote>${x.answer}</blockquote>
      <p class="note">Confianza ${{ high: "alta", medium: "media", low: "baja", none: "ninguna" }[x.confidence]}. ${plural(x.iterations, "búsqueda corregida", "búsquedas corregidas")}, ${plural(x.calls.length, "llamada", "llamadas")} al modelo, ${ms(x.ms)}.</p>
      ${x.stages.grounded === false && x.judged.p != null && html`<p class="note">${r.judge} no ve respaldo para todo lo que dice (seguridad ${pct(x.judged.p)}).</p>`}
      ${x.judged?.unsupported.length > 0 && html`<p><strong>Sin respaldo según el juez:</strong></p><ul>${x.judged.unsupported.map(c => html`<li>${c}</li>`)}</ul>`}
      ${x.evidence.length > 0 && html`<details><summary>Fragmentos que tuvo delante (${x.evidence.length})</summary><ul>${x.evidence.map(e => html`<li>${e}</li>`)}</ul></details>`}`)}`;
  document.getElementById("dialog").showModal();
}
