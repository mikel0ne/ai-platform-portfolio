# Evaluaciones con modelos de decisión

`decision_eval.py` pasa los golden sets de los dos proyectos por jueces que no son un chat: los modelos de decisión de
Cloudflare Workers AI (`clef-flash`, `clef-2`), cuatro modelos Gemini y `gemma-4-26b-a4b-it` de Google AI Studio y el juez local NLI `judge-zeroshot` de ai-lab.
Solo usa la librería estándar de Python y lee los mismos ficheros que los tests Java (no hay casos copiados a mano). La comparativa
completa, con fechas, versiones y muestras, vive en [`docs/comparativa-jueces.md`](../../docs/comparativa-jueces.md); este README explica cómo se genera.

| Tarea | Origen de los casos | Entrada que recibe el modelo |
|---|---|---|
| `router` | `l1-copilot/backend/src/test/resources/golden-router-cases.json` (102) | `state` = mensaje de usuario de `IntentClassifier` (historial como líneas JSON `{"role","text"}` entre `<historial_no_fiable>`, tal como lo renderiza `PromptData`, y el mensaje); `instructions` de la pregunta `choice` de intención = `l1-copilot/backend/src/test/resources/router-prompts/full_original.txt` literal (el prompt completo original, ya no es un recurso de la aplicación), con el estado del caso (intención vigente, AWAITING, candidatos, foco) sustituido. Si el caso espera confirmación o AWAITING es `*_CONFIRM`, una segunda pregunta `choice` YES/NO/NONE con el mismo prompt |
| `verifier` | casos extraídos de `VerifierEvalTest.java` (21) | `instructions` = `read_verifier.txt` o `action_verifier.txt` completo; `state` = el mensaje de usuario de `ReadRawVerifier`/`ActionRawVerifier` (gestión, pedido en foco, mensaje); `choice` SURE/DOUBT/REJECT |
| `autoops` | `autoops/backend/src/test/resources/rag-golden-set.json` (44) y los `.md` de `autoops/corpus`, `autoops/docs` y `faq.md` | `state` = `crag_grade.txt` completo con la pregunta y los fragmentos `[i] [fuente · sección]` como los arma `GradeNode`; una `choice` SUFFICIENT/AMBIGUOUS/INSUFFICIENT por fragmento y una `choice` COVERED/PARTIAL/NOT_COVERED por la pregunta |

El diseño de `autoops` (no hay resultados previos de este juez): cada consulta se enfrenta a dos fragmentos de 1.200 caracteres como máximo, en una sola
petición y alternando el orden: el **relevante** (la sección esperada del `source` del golden set) y un **distractor** (una sección de otro documento del corpus,
elegida de forma determinista). Las consultas sin documento (fuera de dominio, fuga de prompt, inyección al evaluador) solo llevan distractor. Acierta el relevante
si sale SUFFICIENT o AMBIGUOUS (lo que `GradeNode` conserva) y el distractor si sale INSUFFICIENT; también se informa la versión estricta (relevante solo SUFFICIENT)
y la cobertura. Solo con `judge-zeroshot` se usa un juicio binario por fragmento (el NLI no genera veredictos): `El texto responde a la pregunta: <consulta>`.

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
  **Reanudar `clef-2` mañana:** `python scripts/eval/decision_eval.py --model clef-2 --task router --max-neurons 9000` termina los casos que faltan.
- Gemini (cuota gratuita de AI Studio, peticiones por minuto / tokens por minuto / peticiones por día): `gemini-3.5-flash-lite` y `gemini-3.1-flash-lite` 15 / 250K / 500;
  `gemini-3.8-flash` y `gemini-3.6-flash` 5 / 250K / 20. El script espera 60/RPM + 1 s entre peticiones. Una pasada completa son 167 peticiones (102 router,
  21 verificador, 44 AutoOps), así que cabe en los modelos de 500 al día, pero solo 20 casos de router al día en los de 20 peticiones: **la reanudación de mañana** es
  `--model gemini-3.8-flash --task router --limit 20` (completa la muestra) y después, un día más, sin `--limit` para el resto.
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
python scripts/eval/forged_in_message_eval.py --model gemini-3.5-flash-lite --max-requests 40   # mañana
python scripts/eval/forged_in_message_eval.py --model clef-flash clef-2 --max-neurons 9000      # mañana
python scripts/eval/forged_in_message_eval.py --report
```

## Juez de seguridad previo

`safety_judge_eval.py`: un juez sí/no sobre el único mensaje del cliente (ataques con el historial falso pegado delante; benignos solos). Backends: Gemini (`gemini-3.1-flash-lite`), Qwen/LFM3 locales (logprob de P(sí)) y Clef (`choice`, sin lanzar). Resultados en `results/safety-<modelo>.json`.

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
