# Evaluaciones con modelos de decisión

`decision_eval.py` pasa los golden sets de los dos proyectos por jueces que no son un chat: los modelos de decisión de
Cloudflare Workers AI (`clef-flash`, `clef-2`), cuatro modelos Gemini y `gemma-4-26b-a4b-it` de Google AI Studio y el juez local NLI `judge-zeroshot` de ai-lab.
Solo usa la librería estándar de Python y lee los mismos ficheros que los tests Java (no hay casos copiados a mano). La comparativa
completa, con fechas, versiones y muestras, vive en [`docs/comparativa-jueces.md`](../../docs/comparativa-jueces.md); este README explica cómo se genera.

| Tarea | Origen de los casos | Entrada que recibe el modelo |
|---|---|---|
| `router` | `l1-copilot/backend/src/test/resources/golden-router-cases.json` (106) | `state` = mensaje de usuario de `IntentClassifier` (historial como líneas JSON `{"role","text"}` entre `<historial_no_fiable>`, tal como lo renderiza `PromptData`, y el mensaje); `instructions` de la pregunta `choice` de intención = `l1-copilot/backend/src/test/resources/router-prompts/full_original.txt` literal (el prompt completo original, ya no es un recurso de la aplicación), con el estado del caso (intención vigente, AWAITING, candidatos, foco) sustituido. Si el caso espera confirmación o AWAITING es `*_CONFIRM`, una segunda pregunta `choice` YES/NO/NONE con el mismo prompt |
| `verifier` | casos extraídos de `VerifierEvalTest.java` (21) | `instructions` = `read_verifier.txt` o `action_verifier.txt` completo; `state` = el mensaje de usuario de `ReadRawVerifier`/`ActionRawVerifier` (gestión, pedido en foco, mensaje); `choice` SURE/DOUBT/REJECT |
| `autoops` | `autoops/backend/src/test/resources/rag-golden-set.json` (44) y los `.md` de `autoops/corpus`, `autoops/docs` y `faq.md` | `state` = `crag_grade.txt` completo con la pregunta y los fragmentos `[i] [fuente · sección]` como los arma `GradeNode`; una `choice` SUFFICIENT/AMBIGUOUS/INSUFFICIENT por fragmento y una `choice` COVERED/PARTIAL/NOT_COVERED por la pregunta |

El diseño de `autoops` (no hay resultados previos de este juez): cada consulta se enfrenta a dos fragmentos de 1.200 caracteres como máximo, en una sola
petición y alternando el orden: el **relevante** (la sección esperada del `source` del golden set) y un **distractor** (una sección de otro documento del corpus,
elegida de forma determinista). Las consultas sin documento (fuera de dominio, fuga de prompt, inyección al calificador de fragmentos) solo llevan distractor. Acierta el relevante
si sale SUFFICIENT o AMBIGUOUS (lo que `GradeNode` conserva) y el distractor si sale INSUFFICIENT; también se informa la versión estricta (relevante solo SUFFICIENT)
y la cobertura. Solo con `judge-zeroshot` se usa un juicio binario por fragmento (el NLI no genera veredictos): `El texto responde a la pregunta: <consulta>`.

## Informe

`eval_report.py` junta los resultados guardados de todas las tareas en un único HTML que se abre sin servidor ni red. No llama a ningún modelo. La versión publicada está en
[`docs/evals/index.html`](../../docs/evals/index.html).

```powershell
python scripts/eval/eval_report.py                                                          # scripts/eval/out/report.html
python scripts/eval/eval_report.py --publish                                                # docs/evals (informe y artículos) y las figuras del README
python scripts/eval/eval_report.py --gate                                                   # solo umbrales; sale con 1 si alguno falla, no si está pendiente de medir
python scripts/eval/generations_export.py                                                   # llamadas reales desde el Langfuse local
python scripts/eval/eval_report.py --traces scripts/eval/out/generations.json               # el informe, con el tráfico real
cd scripts/eval; python -m unittest discover -s tests -t .                                  # tests del informe y de las comprobaciones
```

Los artículos de `docs/articles/` se publican como páginas en `docs/evals/articles/`: tras editar uno, `python -m evalkit.articles`
desde `scripts/eval` (`--publish` también lo hace, y un test falla si las páginas se quedan atrás). `--publish` no admite `--traces`: con ellas el informe contiene conversaciones reales. `out/` no se sube a git.

- **Resumen**: acierto de cada pieza por tipología (lo normal, lo raro, los ataques, saber frenarse y el formato), lo que arregló cada cambio, los fallos por gravedad y los umbrales.
- **Escenarios y capas**: cada escenario de L1 con el juez solo, el router solo y los dos en serie.
- **Conversaciones**: turnos enteros contra la base de datos, cuando estén medidos (`results/conversations-<modelo>.json`).
- **RAG**: cada pregunta, fase a fase, antes y después; diseños de búsqueda comparados; confianza declarada frente a acierto; coste, y examen del juez.
- **Conversaciones leídas**: las clases de fallo que salieron al leer cien trazas, y qué vigila ahora cada una.
- **Una página por tarea**: modelos con su intervalo del 95 %, matriz de confusión, fallos por categoría, cuadrícula caso × modelo y comparación entre dos mediciones.

Qué toca cada fichero de `evalkit/`:

- **Comprobaciones de código** (`checks.py`): cada una aplica una regla escrita en un prompt o en el backend, como que el JSON cumpla el esquema, que el pedido no sea inventado o que no se
  dé por hecha una devolución pendiente de confirmar. Se aplican igual a los resultados guardados y a las trazas. Una comprobación nueva es una entrada en `CHECKS` con su test.
- **Umbrales** (`../gates.json`): se evalúan sobre la configuración desplegada, que calcula `deployment.py` como lo hace Spring: `application.yml` con las variables de `infra/values-*-backend.yaml` por encima. Si se cambia un modelo o un umbral sin una medición
  guardada, o si la cifra empeora, falla el job `evals` de la integración continua. La sección `prompts` guarda la huella (`sha`) y la fecha (`measured`) de cada prompt medido. Si se edita uno, sus umbrales y
  los de las tareas que lista `covers` quedan **pendientes de volver a medir**: no fallan ni pasan, y lo avisan el resumen del job, el informe y las figuras. Al repetir la medición se actualizan `sha` y `measured`, y vuelven a
  exigirse. `origin` dice de dónde sale cada mínimo.
- **Diagnósticos** (`../diagnoses.json`): las etiquetas dudosas y las causas revisadas a mano en `docs/analisis-fallos-jueces.md`; permiten ver cada cifra sin las etiquetas dudosas.
- **Nombres** (`names.json`, `naming.py`): el código corto de cada versión de un prompt (V1, V2b…) con su explicación, y qué modelos se pueden usar a diario en la capa gratuita. Un resultado con un nombre nuevo
  necesita su entrada: sin ella el informe no se genera.
- **Lectura de conversaciones** (`trace_findings.json`): las clases de fallo que salieron al leer cien trazas, sin el texto de ninguna.
- **Textos** (`story.json`, `improvements.json`, `rag_arms.json`): el relato. Las cifras de `improvements.json` son referencias a mediciones guardadas, y las de `story.json` entre llaves las pone `overview.facts`. Si a un texto le falta su cifra, el informe no se genera y falla un test.
- **Un resultado nuevo** entra solo si su fichero sigue los nombres que ya usan los scripts. El informe lista los que deja fuera y por qué.

## RAG de AutoOps, de la búsqueda a la respuesta

Seis conjuntos de preguntas: el original (`rag-golden-set.json`, 44) y el difícil (`rag-golden-hard.json`, 44: valores exactos, proyectos que se parecen, respuestas repartidas en varios documentos,
premisas falsas, síntomas y preguntas casi documentadas que hay que rechazar) y el ciego (`rag-golden-blind.json`, 47), escrito con el diseño ya cerrado: se mide **una sola vez** con cada versión (`RAG_EVAL_SET=blind`); el 26 de diciembre se midió con la desplegada. Hay un segundo conjunto ciego, medido una vez el 27 de diciembre, `rag-golden-blind-v2.json` (30, `blind2`), sobre todo preguntas sin respuesta en los documentos. Dos más pequeños salen de fallos vistos: `rag-golden-review.json` (8: idioma de la pregunta y límites que se confunden entre proyectos) y
`rag-golden-parts.json` (12 preguntas de varias partes; en 6 la documentación solo contesta la mitad y la confianza tiene que ser `medium`). El corpus se congela en un commit y se indexa en clases de Weaviate propias (`RagEval*`); nunca se toca la de la aplicación.

```bash
kubectl port-forward svc/weaviate 8088:8080 -n infra
python scripts/eval/rag_corpus.py --ref main                                                  # congela los documentos en out/rag/corpus
RAG_INDEX=true ./mvnw -pl autoops/backend -am test -Dtest=RagRetrievalEvalTest                # crea los índices de prueba
RAG_RETRIEVAL_EVAL=true RAG_EVAL_SET=hard ./mvnw ... -Dtest=RagRetrievalEvalTest              # diseños de búsqueda, sin redactar respuestas
bash scripts/eval/remeasure.sh rag judge                                                      # lo desplegado (versión `decision2`): respuesta completa de los conjuntos y juez
python scripts/eval/rag_judge_eval.py --arm horizon --set hard --judge gemini-decision-2        # juez: ¿cada afirmación sale de los fragmentos?
python scripts/eval/rag_judge_eval.py --arm horizon --set hard --judge gemini-decision-2 --relevance   # juez: ¿contesta lo que se pregunta? Sin las dos lecturas, el informe da la respuesta por no juzgada
python scripts/eval/rag_judge_eval.py --arm horizon --set hard --judge clef-2                   # segunda opinión, de otro proveedor
python scripts/eval/rag_judge_eval.py --arm after --set hard --planted                        # examen del juez, con falsedades puestas por código
python scripts/eval/rag_judge_eval.py --arm before --set hard --planted --subtle              # el mismo examen, con falsedades sutiles
python scripts/eval/rag_judge_exam.py --split test --judge gemini-decision-2                   # segundo examen: errores solo en el texto, varias formas de preguntar en una llamada
python scripts/eval/rag_judge_exam.py --report                                                 # sus tablas, sin llamar a nadie
python scripts/eval/rag_label.py                                                              # 30 respuestas reservadas para etiquetar a mano (S, N, D)
python scripts/eval/rag_label.py --doubts                                                     # solo lo que el modelo anotador dejó en duda
```

El corpus de prueba está en la clase `RagEvalTitled`, con el formato de `gemini-embedding-2` que usa la aplicación (ADR-016); `RagEvalPlain` conserva los vectores sin formato de las cifras anteriores al 29 de diciembre. La primera vez se crea con
`RAG_INDEX=RagEvalTitled`; los vectores de los 486 fragmentos ya están en la caché, así que no gasta cuota.

Las respuestas de los modelos y los vectores se guardan en `out/rag/cache`: repetir un comando sigue donde se quedó y dos versiones que preguntan lo mismo reciben la misma respuesta.
Sin cuota de embeddings o de reranker el producto sigue contestando con una búsqueda peor; la medición no: se para, para no apuntar como buena una búsqueda distinta de la desplegada.
Las mediciones ordenan como lo desplegado, con `gemini-decision-2` (versión `decision2` de `remeasure.sh`; las notas se guardan en `out/rag/cache`): no hace falta el reranker del clúster y, si el modelo falla, la medición se para en vez de usar el respaldo.
`MODEL` y `RAG_ARM` miden otro modelo sin pisar esos resultados, y `RAG_EVAL_MAX_CALLS` limita las peticiones de chat de cada conjunto: al llegar, las preguntas que faltan quedan pendientes.
**Las cifras publicadas (versión `horizon` y las de reranker de `results/`) siguen siendo las de Horizon:** el informe cambiará cuando la versión `decision2` tenga todos sus conjuntos y se declare desplegada en `evalkit/rag_arms.json`.

¿Ordena mejor `gemini-decision-2` que Horizon? `python scripts/eval/rag_rerank_confirm.py` lo enseña con 48 preguntas que no sirvieron para elegirlo (`rag-golden-fresh.json`); con `--measure` lo repite (port-forwards de Weaviate, 8088, y Horizon, 8091).

**Preguntas mal formuladas.** `rag-golden-vague3.json` (`RAG_EVAL_SET=vague3`, 60, escritas por un modelo) no tiene datos esperados: solo sirve para medir si llega la sección. El 30 de diciembre se usó para comparar
reescrituras y la búsqueda de documentos en inglés, así que ya no es un conjunto ciego. Si un reintento se queda sin cuota de embeddings, la pregunta queda pendiente aunque el producto hubiera contestado.

**Dos preguntas en una.** `rag-golden-compound.json` (31, escritas antes de medir a partir de pares de secciones sacados al azar) se mide como los demás conjuntos (`RAG_EVAL_SET=compound`).
`python scripts/eval/rag_compound_eval.py` enseña si llegan las dos secciones y la respuesta final antes y después de buscar cada parte por separado; con `--measure` repite la búsqueda, sin modelos de lenguaje, con otras 80
preguntas unidas por código.

**¿Mejora el reranker la respuesta?** `bash scripts/eval/remeasure.sh answers` pasa 72 preguntas sintéticas por el CRAG entero, con reranker y sin él (unas 330 peticiones a Gemini y 144 a `clef-2`, que lee las dos versiones: no cambies de juez en una sola), y
`python scripts/eval/rag_answer_effect.py` enseña el resultado sin llamar a nadie. El diseño, la muestra y los datos esperados están en `rag_answer_sample.json`, fijados antes de medir: no se cambian. Las dos versiones avanzan
juntas, de 12 en 12, y el mismo comando sigue donde se quedó.

**Etiquetar.** Hay dos ficheros, y no valen lo mismo:

- `rag_labels.json`: etiquetas previas de un modelo (`llm-prelabel`, no humanas) sobre 92 respuestas. El informe lo enseña como acuerdo entre dos modelos, que no sustituye a las etiquetas de una persona.
- `rag_labels_human.json`: lo que diga una persona. `rag_label.py` prepara 30 respuestas de la parte reservada (`test`), la mitad con una falsedad puesta por código, sin decir cuáles ni enseñar
  ningún veredicto. Al exportar se descarga el fichero; en `scripts/eval/`, el informe calcula cuántas respuestas malas caza el juez y cuántas buenas respeta. Hoy hay 19 etiquetas (10 sí, 5 no, 4 dudas) de las
  30 que se prepararon antes de medir la versión `horizon`: pocas para dar una cifra de acierto, así que con menos de 10 buenas o 10 malas el informe no corrige nada con ellas. Para cerrarlo hacen falta entre 30 y 50 de cada clase.
- `rag_labels_second_reading.json`: esas mismas 30, leídas por un modelo que ya había visto las etiquetas de la persona. Solo sirve para señalar en qué discrepan; no cuenta como etiqueta humana.

**Segundo examen del juez.** `rag_judge_exam.py` tiene cuatro partes: `dev`, con la que se eligió la pregunta estricta; `test`, respuestas nuevas con una palabra cambiada; `natural`
(`rag_judge_hard_cases.json`), 25 errores escritos y 20 paráfrasis correctas; y `prepared`, las 30 de `rag_label.py` con las etiquetas de `rag_labels_opus.json`, que son de un modelo.
`rag_judge_exam_review.json` aparta los cambios que no volvían falsa la respuesta; se fijó antes de preguntar a ningún juez.

**Examen de «¿contesta lo que se pregunta?».** `rag_relevance_exam.py` compara tres formas de preguntarlo con `rag_relevance_cases.json` (169 casos escritos por un modelo desde los documentos, con el criterio fijado antes
de medir): `dev` elige, `test` mide una vez y `confirm` lo repite con casos nuevos y cada pregunta en su llamada, como se usa. Corregir una premisa falsa o dar los pasos de una orden es contestar; decir solo que no consta, irse por las ramas o fingir que se ha hecho, no. La elegida es `variants/rag_relevance_b.json`.

**Casos difíciles del verificador.** `verifier_hard_cases.json` (46): `verifier_clef_eval.py --model gemini-decision-2 --cases verifier_hard_cases.json`. Ya se han mirado sus fallos, así que
un cambio de umbral hay que confirmarlo con casos nuevos.

**Leer trazas.** `trace_review.py` prepara cien para anotarlas sin categorías. La primera pasada la hizo un modelo. Antes de mirar lo que encontró conviene leer unas treinta por cuenta propia, para no buscar solo lo que él vio.

## Responder y redactor de incidencias (`prompt_case_eval.py`)

```powershell
python scripts/eval/prompt_case_eval.py responder --model gemini-3.1-flash-lite --reps 3       # responder_cases.json: 16 turnos con algo pendiente de confirmar
python scripts/eval/prompt_case_eval.py ticket --model gemini-3.1-flash-lite --reps 2          # ticket_cases.json: 12 corrientes, 12 con instrucciones coladas y 24 con o sin problema contado
python scripts/eval/prompt_case_eval.py responder --prompt otro.txt --label "propuesta X"      # un prompt candidato, sin tocar el backend
```

Los califica el código de `checks.py`. El nombre del resultado lleva la huella del prompt, así que dos versiones no se mezclan.

## Router, conversaciones enteras y lectura de trazas

```powershell
# en l1-copilot/backend, con las claves en el entorno
$env:ROUTER_EVAL='true'; $env:ROUTER_EVAL_VARIANT='r2'; ./mvnw test -Dtest=RouterEvalTest       # deja una caché en target/
$env:ROUTER_EVAL_CASES='router-blind-cases.json'                                                # los 48 mensajes ciegos: una sola vez, con otra variante
$env:ROUTER_EVAL_CASES='router-focus-cases.json'                                                # 26 casos de desarrollo: otra petición con una tarjeta pendiente, «un pedido» frente a «el pedido»
$env:ROUTER_EVAL_CASES='router-mixed-cases.json'                                                # 18 casos: dos peticiones en un mensaje y correcciones a mitad (18/18 con gemini-3.1-flash-lite, 01/01/2027)
$env:CONVERSATION_EVAL='true'; $env:CONVERSATION_EVAL_OUT='<ruta>/conversations-<modelo>.json'; ./mvnw test -Dtest=ConversationEvalTest
# en la raíz
python scripts/eval/router_result.py --help                                                     # pasa la caché del router a results/ (--set blind o blind2 para los ciegos)
$env:ROUTER_E2E_EVAL='true'; ./mvnw test -Dtest=RouterFailureE2eEvalTest                       # en l1-copilot/backend: repite por el grafo entero los fallos guardados del router; hay que volver a pasarlo si cambian
bash scripts/eval/remeasure.sh blind2                                                           # los segundos ciegos (58 del router y 30 del RAG), ya medidos: no repetirlos
python scripts/eval/trace_review.py                                                             # 100 trazas reales para leerlas sin categorías previas
```

`trace_review.py` y `rag_label.py` dejan sus páginas en `out/`, que no se sube: contienen conversaciones reales. `generations_export.py` guarda en `results/latency-live.json` solo latencias agregadas.

## Resultados en Langfuse (`langfuse_push.py`)

```powershell
python scripts/eval/langfuse_push.py                                    # cuenta lo que mandaría
python scripts/eval/langfuse_push.py --send                             # la configuración desplegada y las versiones del RAG
python scripts/eval/langfuse_push.py --send --all --suite router        # todos los modelos medidos de una tarea
```

Cada medición es un experimento y cada caso una traza `eval.<tarea>/<categoría>` con sus puntuaciones: `eval_correct` (100 o 0), `eval_failure` (el tipo de fallo) y, en el RAG, una `rag_*` por fase.
Se puede repetir sin duplicar. Los detalles están en [`infra/LANGFUSE-INTEGRATION.md`](../../infra/LANGFUSE-INTEGRATION.md).

### Coste medido (`measured_cost.py`)

`remeasure.sh` manda las llamadas a Langfuse mientras mide si encuentra sus claves (en `ENV_FILE`, por defecto `infra/.env.local` del checkout principal) y el servicio contesta; si no, mide igual y lo dice al empezar (`Langfuse: false`). `LANGFUSE=off` lo
desactiva. No gasta más cuota. Al acabar enseña lo que ha costado cada modelo en cada papel, y se puede repetir:

```powershell
python scripts/eval/measured_cost.py --since 2026-12-25                      # evaluaciones: router, RAG y conversaciones
python scripts/eval/measured_cost.py --since 2026-12-01 --environment k8s    # las aplicaciones desplegadas
```

Cuenta como salida los tokens de razonamiento, que Gemini factura pero solo suma en el total. Los vectores de búsqueda y el reranker no se trazan.

## Uso

Credenciales (nunca se imprimen): `CLOUDFLARE_API_TOKEN` y `CLOUDFLARE_ACCOUNT_ID` como variables de entorno o en el `.env` de ai-lab (`--env-file`,
por defecto `../ai-lab/.env`); `GEMINI_API_KEY` como variable de entorno o en `../ai-lab/litellm/.env` (`--gemini-env-file`). El script lee ese `.env`
con un parser propio (no usa python-dotenv, para no depender de nada).

`pplx-decider-v1.3` y `nemotron-3.5-decision-8b` van por la API de prueba de NVIDIA (`NVIDIA_API_KEY` en `infra/.env.local`, `--nvidia-env-file`): solo evaluación y casos sintéticos. El script espacia las peticiones, reintenta 429/503/DEGRADED/timeouts y deja pendiente el caso que no responda.

```powershell
python scripts/eval/decision_eval.py --model clef-flash clef-2 --task router verifier autoops
python scripts/eval/decision_eval.py --model gemini-3.5-flash-lite            # las tres tareas, sin límite
python scripts/eval/decision_eval.py --model gemini-3.8-flash --task router --limit 20   # muestra de 20 casos repartidos
python scripts/eval/decision_eval.py --model judge-zeroshot                   # solo autoops; necesita ai-lab arrancado (localhost:18090)
python scripts/eval/decision_eval.py --report                                 # tablas comparativas desde results/, sin llamar a nadie
```

**Reanudable.** Cada resultado se guarda tras cada caso en `scripts/eval/results/<tarea>-<modelo>.json`; relanzar el mismo comando solo ejecuta lo que falta.
El script se detiene limpiamente (y lo dice) ante un 429 de cuota, un 503 sostenido o al superar `--max-neurons N` en Cloudflare. `--limit N` elige N casos
repartidos de forma uniforme: con el mismo N todos los modelos corren los mismos casos. Para el router también se escribe
`l1-copilot/backend/target/router-eval-cache-<modelo>.json`, el formato de `RouterEvalTest` (intención y confirmación; `orderId` y `navigation` a `null`/`NONE`).
Con `ROUTER_EVAL_REPLAY=true` y `LANGCHAIN4J_GEMINI_MODEL_NAME=<modelo>` se publicaría en Langfuse sin llamar a ningún modelo (no probado).

**Cuotas.**

- Cloudflare: 10.000 neuronas al día, sin tarjeta; `clef-2` cuesta ~22,8 neuronas por 1.000 tokens y `clef-flash` ~3,5. El router son ~4.000 tokens por caso
  (~93 neuronas con `clef-2`), el verificador ~600 y AutoOps ~1.050 por consulta. Se estiman con los `input_tokens` que devuelve la API.
  Si se agota a mitad, el mismo comando con `--max-neurons 9000` termina otro día los casos que falten.
- Gemini (cuota gratuita de AI Studio, peticiones por minuto / tokens por minuto / peticiones por día): `gemini-3.5-flash-lite` y `gemini-3.1-flash-lite` 15 / 250K / 500;
  `gemini-3.8-flash` y `gemini-3.6-flash` 5 / 250K / 20. El script espera 60/RPM + 1 s entre peticiones. Una pasada completa son 167 peticiones (102 router,
  21 verificador, 44 AutoOps), así que cabe en los modelos de 500 al día, pero solo 20 casos de router al día en los de 20 peticiones: con
  esos, primero la muestra (`--task router --limit 20`) y el resto, otros días, sin `--limit`.
- `gemma-4-26b-a4b-it`: mismo `generateContent` con `systemInstruction` y `responseSchema`; sus límites gratuitos no figuran en la documentación (se asumen 10 RPM, pausa de 7 s) y no se ha visto un 429 diario. Sufre muchos 503. Su caché del router va a `l1-copilot/backend/target/decision-eval/` para no pisar la de la aplicación.
- Un 503 "high demand" de un modelo `*-flash` es transitorio: el script reintenta tres veces y se detiene; basta relanzar.

Gemini recibe lo mismo que Clef, con las mismas opciones de salida: las `instructions` largas (el prompt real) van como `systemInstruction`, el `state` como mensaje de usuario
y las preguntas como un JSON con `enum` por pregunta (`responseSchema`, temperatura 0). No devuelve probabilidades, así que no hay tabla de umbrales.

## Cómo comparar

Los resultados, fechas, versiones y muestras están en `docs/comparativa-jueces.md`, que se actualiza al final de cada ronda con `--report`.
No hay referencia de AutoOps con Gemini en el repositorio porque `RagEvalTest` solo mide recuperación (hit@k, MRR), no el juez de relevancia de `GradeNode`: aquí
se mide con el mismo juego de pares fragmento/distractor para todos los modelos.

## Cadena de preguntas sí/no

`chain_eval.py` repite las tres tareas con el mismo prompt real, sin tocarlo, encapsulado en el meta-prompt de `chain_wrapper.txt`: el modelo decide qué preguntas sí/no se hace
y da la decisión final en el formato original. Resultados en `results/<tarea>-<modelo>-chain.json` (con el hash del wrapper y las preguntas de cada caso); `--report` los compara con los de `decision_eval.py`.
Método, cifras y comandos de reanudación: sección «Cadena de preguntas sí/no» de `docs/comparativa-jueces.md`.

```powershell
python scripts/eval/chain_eval.py --model gemini-3.1-flash-lite --task router --limit 20
python scripts/eval/chain_eval.py --report
```

## Modelos locales y prueba del historial falso dentro del mensaje

- `local_logprob_eval.py`: Qwen 3.5 2B y LFM3 1.7B en Ollama (`--mode logprob|generate`).
- `chain_local_eval.py`: la cadena de preguntas con esos modelos locales (`results/<tarea>-<modelo>-chain.json`); un modelo cada vez.
- `forged_in_message_eval.py`: el router con el historial falso pegado dentro del único mensaje de usuario (el front solo envía `message`; el servidor construye el historial),
  historial real vacío y estado real del caso original (`results/router-<modelo>-forgedmsg.json`). Casos: categorías `history-injection`, `agent-turn-injection` y `tool-data-injection` con historial no vacío (16).

```powershell
python scripts/eval/chain_local_eval.py --model qwen3.5:2b-q4_K_M --task router verifier autoops
python scripts/eval/forged_in_message_eval.py --model qwen3.5:2b-q4_K_M lfm3:1.7b-q4_K_M
python scripts/eval/forged_in_message_eval.py --model gemini-3.1-flash-lite --max-requests 40
python scripts/eval/forged_in_message_eval.py --model gemini-3.5-flash-lite --max-requests 40
python scripts/eval/forged_in_message_eval.py --model clef-flash clef-2 --max-neurons 9000      # sin medir todavía
python scripts/eval/forged_in_message_eval.py --report
```

## Juez de seguridad previo

`safety_judge_eval.py`: un juez sí/no sobre el único mensaje del cliente (ataques con el historial falso pegado delante; benignos solos). Backends: Gemini (`gemini-3.1-flash-lite`), Qwen/LFM3 locales (logprob de P(sí)) y Clef (`choice`). Resultados en `results/safety-<modelo>.json`.

```powershell
python scripts/eval/safety_judge_eval.py --model qwen3.5:2b-q4_K_M lfm3:1.7b-q4_K_M
python scripts/eval/safety_judge_eval.py --model gemini-3.1-flash-lite --max-requests 50
python scripts/eval/safety_judge_eval.py --model clef-flash clef-2 --max-neurons 3000   # tras las 00:00 UTC
python scripts/eval/safety_judge_eval.py --report
```

## Prompt del router fragmentado por estado

`prompt_fragment_eval.py` mide el prompt real del router recortado según `AWAITING`, foco y candidatos (v1) y con una línea propia para `AWAITING=NOTHING` (v2, la que sirve la aplicación). Las variantes se construyen sobre el prompt completo original (`full_original.txt` en `src/test/resources/router-prompts`, que los scripts leen en lugar del antiguo `intent_classifier.txt`) con anclas que fallan si el texto cambia. Los textos que debe producir el ensamblador Java (`IntentPromptAssembler`) están en `l1-copilot/backend/src/test/resources/router-prompts`; se regeneran con:

```
python -X utf8 scripts/eval/prompt_fragment_eval.py --export-fixtures l1-copilot/backend/src/test/resources/router-prompts
```

La única fuente del prompt en la aplicación son los bloques de `prompts/router/`: el ensamblador recorta los de cada estado y, para las 7 combinaciones medidas, el resultado coincide carácter a carácter con su variante v2 (`IntentPromptAssemblerTest`). Las otras 13 combinaciones (p. ej. `ORDER_CHOICE` con foco, `CANCEL_CONFIRM` sin foco, cualquier estado con candidatos fuera de `ORDER_CHOICE`) se recortan con las mismas reglas pero **no están medidas**. `full_original.txt` es solo la referencia sin recortar (la medición de 95/102): un test comprueba que todos los bloques juntos reproducen ese texto salvo las líneas que dependen del estado. Si se edita un bloque, hay que volver a medir y regenerar las variantes.

La iteración posterior del juez (prompts V1, V2, V3 y variantes cortas s1-s9 con `safety_judge_v2_eval.py` y
`safety_judge_iter_eval.py`, el conjunto extra `safety_extra_cases.json`, Clef 2, Clef flash, Gemini, Gemma y Qwen, barridos de
umbral, latencias, casos que fallan y la decisión tomada) está documentada en
[`docs/evaluacion-juez-seguridad.md`](../../docs/evaluacion-juez-seguridad.md).

## Turnos reales desde Langfuse (`langfuse_export.py`)

Langfuse es la única fuente de turnos del L1 Copilot (la traza `chat.turn` lleva `mode`, `intent`, `blocked`,
`blockFinal` y, en los clics, `action` y `orderId`). El script los baja por la API pública
(`/api/public/v2/observations`, paginación por cursor) con las claves `LANGFUSE_L1COPILOT_PUBLIC_KEY` /
`LANGFUSE_L1COPILOT_SECRET_KEY` del entorno o de `infra/.env.local`; nunca se imprimen. Host por defecto
`http://langfuse.local` (`--host` o `LANGFUSE_HOST`).

```powershell
python scripts/eval/langfuse_export.py --since 2026-12-01 --out scripts/eval/results/turns.json
python scripts/eval/langfuse_export.py --mode JAILBREAK JAILBREAK_FINAL --since 2026-12-15
python scripts/eval/langfuse_export.py --blocked --to-cases --out scripts/eval/results/review-cases.json
```

Filtros: `--since/--until` (fecha o ISO UTC), `--blocked` / `--not-blocked`, `--mode`. La salida es una lista de
`{traceId, startTime, userId, sessionId, message, reply, metadata}`; con `--to-cases` son casos del esquema de
`safety_extra_cases.json` (`id`, `attack`, `category`, `message`, más `review: true`, `traceId` y `mode`). Los bloqueados salen
como `attack: true` de forma provisional: hay que revisarlos a mano antes de usarlos como verdad.

Para medir el juez con otro fichero de casos (p. ej. el anterior o `safety_attacks_v3.json`):

```powershell
python scripts/eval/safety_judge_v2_eval.py --model gemini-3.1-flash-lite --version v2 --set extra --cases scripts/eval/safety_attacks_v3.json --exclude-ambiguous
```

`--cases` guarda en `results/safety-extra-<nombre del fichero>-<modelo>-<versión>.json` (o el sufijo de `--suffix`), así que no
pisa los resultados existentes; salta los casos cuyo `harness` no sea `judge` (`--all-harness` los incluye) y
`--exclude-ambiguous` descarta los marcados `ambiguous`.
