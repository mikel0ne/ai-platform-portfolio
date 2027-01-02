# 03 — Tools MCP y el bucle correctivo (corazón del sistema)

Catálogo de las herramientas que AutoOps publica por MCP y diseño del **núcleo RAG correctivo** (CRAG) que hay
detrás de `search_docs`. El protocolo MCP lo gestiona **Spring AI MCP Server**: basta anotar métodos con
`@Tool` y registrarlos. El razonamiento sobre las salidas lo hace el **cliente MCP** (Claude Code/Copilot); las
tools devuelven **datos estructurados y deterministas**.

## 1. Catálogo de tools

```mermaid
flowchart LR
    subgraph Docs
        BD[search_docs<br/>RAG avanzado / CRAG]
    end
    subgraph Kubernetes["Kubernetes (read-only)"]
        DP[diagnose_pod<br/>dossier compuesto]
        EP[list_pods]
        LW[list_workloads]
        DE[describe_pod]
        EV[list_events]
        LP[pod_logs]
    end
    subgraph Observabilidad
        CL[query_logs<br/>histórico cross-pod]
    end
    BD --> WV[(Weaviate)]
    DP & EP & LW & DE & EV & LP --> K[API Kubernetes]
    CL --> LK[(Loki)]
```

### 1.1 Documentación

| Tool | Parámetros | Devuelve |
|---|---|---|
| `search_docs` | `query: String`, `k: int = 5` (tope `autoops.crag.k-max`) | `Untrusted<RagResult>`: fragmentos relevantes con su fuente, sección y score, las `iterations` del bucle y la `confidence` (`high \| medium \| low \| none`), tras híbrido + reranking + bucle CRAG. |

### 1.2 Kubernetes (todas de solo lectura)

> **Límites comunes a estas tools y a `query_logs`** ([modelo de amenazas](../threat-model.md)): solo los namespaces de
> `autoops.tools.allowed-namespaces` (cualquier otro se rechaza antes de llamar a Kubernetes o a Loki). `diagnose_pod`,
> `list_events`, `pod_logs`, `query_logs` y `search_docs` devuelven `{ notice, data }`: `data` es texto de las cargas de trabajo o de los documentos, con las
> credenciales reconocibles tapadas y sin caracteres invisibles, y `notice` avisa de que no es de fiar.

| Tool | Parámetros | Devuelve |
|---|---|---|
| `diagnose_pod` | `namespace`, `name` | Dossier: fase, condiciones, motivo de no-Ready, eventos recientes, reinicios por contenedor y cola de logs. **Una llamada, todo el contexto.** |
| `list_pods` | `namespace`, `selector?` | Pods con fase, READY, reinicios y antigüedad. |
| `list_workloads` | `namespace?` | (sin `namespace`, los de todos los permitidos) Deployments/StatefulSets/DaemonSets con réplicas deseadas vs disponibles. |
| `describe_pod` | `namespace`, `name` | Detalle tipo `kubectl describe` (contenedores, imágenes, requests/limits, condiciones). |
| `list_events` | `namespace`, `object?` | Hasta 50 eventos recientes del namespace u objeto. |
| `pod_logs` | `namespace`, `name`, `container?`, `lines=200` (máx. 1000), `previous=false` | Cola de logs (o del arranque anterior si `previous`). |

> **`diagnose_pod` es la tool estrella**: encapsula el "dossier" que antes era un nodo del grafo. El cliente
> suele empezar por ella y, si necesita más, pide piezas sueltas (`pod_logs`, `list_events`).

### 1.3 Observabilidad (Loki)

| Tool | Parámetros | Devuelve |
|---|---|---|
| `query_logs` | `namespace`, `pod?`, `container?`, `text?`, `from?`, `to?`, `windowMinutes=15` (máx. 1440), `lines=200` (máx. 1000) | Lista de líneas de log (Loki), aplanadas y ordenadas cronológicamente, de **varios pods/namespaces a la vez** en una ventana de tiempo. |

`pod_logs` solo ve el pod actual (equivalente a `kubectl logs`); `query_logs` complementa eso con histórico
agregado y correlación entre pods. Sin `from`/`to`, consulta los últimos `windowMinutes` hasta ahora. Para
acotar a un instante muy concreto (p. ej. correlacionar con un timestamp ya visto en otro log al encadenar
llamadas entre servicios), `from`/`to` aceptan ISO-8601 con milisegundos
(`2026-06-26T14:32:07.123Z`) — no hace falta una unidad distinta para precisión fina, basta con pasar el rango
exacto.

### 1.4 Conectividad y diferida

`ping(message)` (`DiagnosticsTools`) devuelve un eco con marca de tiempo: sirve para comprobar que el cliente
alcanza el servidor. `validar_manifiesto(yaml)` — validación sin estado (sintaxis + esquema + políticas) — es útil
pero **no** es depuración de runtime; se pospone.

## 2. Implementación de una tool (Spring AI)

Cada tool es un método `@Tool` en un bean de Spring. Spring AI genera el esquema MCP a partir de la firma y los
`@ToolParam`. Extracto real de `KubernetesTools`:

```java
@Component
@RequiredArgsConstructor
public class KubernetesTools {

    private final K8sInspectionService k8s;   // fabric8, read-only

    @Tool(name = "diagnose_pod",
          description = "Diagnostic dossier for a pod: phase, conditions, not-ready reason, containers with restarts, "
                  + "recent events and log tail. Start here to debug a failing pod.")
    public Untrusted<PodDiagnosis> diagnosePod(
            @ToolParam(description = "Pod namespace") String namespace,
            @ToolParam(description = "Pod name") String name) {
        return Untrusted.of(k8s.diagnose(namespace, name));   // objeto estructurado → MCP lo serializa a JSON
    }
    // list_pods, list_workloads, describe_pod, list_events y pod_logs siguen el mismo patrón
}
```

Las descripciones de las tools van en inglés (es lo que lee el cliente MCP). Registro en el servidor MCP:

```java
@Configuration
public class McpConfig {

    @Bean
    public ToolCallbackProvider autoopsTools(DiagnosticsTools diagnostics, DocsTools docs,
                                             KubernetesTools kubernetes, ObservabilityTools observability) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(diagnostics, docs, kubernetes, observability)
                .build();
    }
}
```

`application.yml` (transporte y metadatos del servidor):

```yaml
spring:
  ai:
    mcp:
      server:
        name: autoops-mcp
        type: SYNC
        protocol: STREAMABLE
        streamable-http:
          mcp-endpoint: /mcp
          keep-alive-interval: 20s   # los clientes basados en Node/undici cortan conexiones inactivas a los ~300 s
```

Un filtro exige la cabecera `X-MCP-Token` en `/mcp` con el valor de `autoops.mcp.token` (`AUTOOPS_MCP_TOKEN`); sin token
configurado el endpoint queda cerrado (401), también en local.

El `K8sInspectionService` y el cliente fabric8 read-only se detallan en [04-organizacion-codigo.md](04-organizacion-codigo.md)
y en la guía de infraestructura `02-topologia-kubernetes.md` (RBAC).

## 3. El núcleo: RAG correctivo (CRAG) con LangGraph4j

`search_docs` no es una búsqueda simple: corre un **bucle que valida la calidad y reacciona**. Es un flujo
**cíclico**, así que se implementa con **LangGraph4j** (regla del repo para grafos de estado).

```mermaid
flowchart TB
    START((una pregunta, o una parte)) --> translate[translate<br/>al otro idioma]
    translate --> retrieve[retrieve<br/>búsqueda híbrida<br/>fusiona con las vueltas previas]
    retrieve --> topK[topK<br/>recorta a k]
    topK --> grade[grade<br/>¿los fragmentos contestan?<br/>modelo de decisión, o LLM si falla]
    grade -->|ok: contestada con seguridad, o iter agotadas| expand[expand<br/>auto-merging de sección]
    grade -->|retry: no contesta o hay duda · iter < max| rewrite[rewrite<br/>reformular + ampliar k]
    rewrite --> retrieve
    expand --> END((END))
```

La configuración sale de medirla el 24 y el 26-12-2026 (`scripts/eval/README.md`) con 238 preguntas generadas a partir de los
documentos y 33 escritas a mano. Con los vectores de `gemini-embedding-001`, entre las 238, la sección correcta queda la primera, o entre las cinco primeras, en:

| Orden de los resultados | Primera | Entre 5 |
|---|---|---|
| Híbrida, `alpha` 0,5 | 99 | 177 |
| Híbrida, `alpha` 0,65 | 109 | 190 |
| Híbrida, `alpha` 0,5, y decide el reranker inglés que hubo en el clúster | 72 | 142 |
| `alpha` 0,65 y un voto de `bge-reranker-base` (la anterior) | 112 | 192 |
| `alpha` 0,65 y un voto de Horizon small | 120 | 196 |
| **`alpha` 0,65 y decide Horizon small (la actual)** | **132** | **193** |

El peso de los vectores mete más secciones entre las cinco primeras; Horizon las pone la primera: frente a la misma búsqueda sin él
gana 42 preguntas y pierde 19 (p = 0,004). Entre las cinco primeras queda a la par (gana 14, pierde 11). Con los vectores de la
aplicación (`gemini-embedding-2`, medido el 28-12-2026) el orden de los diseños se mantiene y Horizon mejora con claridad las dos cosas: 134 primeras en vez de 99 y
195 entre cinco en vez de 177 (p < 0,001). La mejora llega a la respuesta: en las 24 preguntas donde cambia si la sección correcta está entre las
cinco, las respuestas correctas pasan de 18 a 24 sin perder ninguna (p = 0,03); en las otras 48 medidas quedan a la par (gana 2, pierde 3). Con él, `alpha` 0,75 no mejora a 0,65 (132 y 191), así que se queda en 0,65. En las 33 difíciles
la búsqueda ya lo encuentra casi todo y quedan a la par: 28 primeras en vez de 25, y 30 entre cinco en vez de 32. Las variantes de la
consulta antes de la primera búsqueda se quitaron: medidas con lo desplegado, no cambiaban nada en 90 preguntas sencillas, y en las dobles
dejaban las dos mitades en la misma frase. Lo que ayuda en esas es buscar cada parte por separado, desde el principio (ADR-020).

Estrategias, por orden de retorno:

1. **Búsqueda híbrida** (vector + BM25) — nativa en Weaviate, con `alpha` configurable (`autoops.crag.alpha`).
2. **Reranking** — `RerankingRetriever` da los primeros resultados (título, sección y texto) y la pregunta
   original a un reranker, y su orden es el definitivo. Son 10 en la primera búsqueda (`rerank-candidates`), 20 en el primer reintento y 25 en el
   segundo (`rerank-candidates-step`, con tope `rerank-candidates-max`), más los de la vuelta anterior, sin recortar antes de ordenar. `FallbackReranker` prueba dos: **`gemini-decision-2`** (API de decisiones de
   Gemini: una llamada por reordenación, una pregunta sí/no por fragmento, y P(sí) es la puntuación) y **Horizon small**, un cross-encoder
   desplegado en el clúster (`infra/components/reranker`), si el primero da 429, tarda más de 3 s o falla; el salto es inmediato, sin
   reintentos. Tras 5 fallos seguidos (tiempo agotado, conexión o 5xx; un 429 o un 503 no cuentan) un reranker se salta durante 30 s y
   luego una sola llamada lo prueba (`autoops.reranker.failure-threshold` y `cooldown`). Si fallan los dos, queda el orden de la búsqueda.
   Las notas de `gemini-decision-2` se guardan en el estado y solo se puntúan los fragmentos nuevos; Horizon, en cambio, los puntúa todos, porque
   sus notas no son comparables (ADR-016). Hay una llamada por vuelta del bucle, nunca varias en paralelo dentro de una consulta. El texto de la petición es el medido
   (ADR-015): cambiarlo invalida las cifras. `autoops.reranker.decision-model` vacío deja solo Horizon.
3. **Separar las preguntas dobles antes de buscar** (`QuestionSplitter`, ADR-020) — un solo vector para dos cosas tapa una de ellas. `gemini-decision-1`
   dice si la pregunta pide varias cosas y, desde una probabilidad de 0,6 (`min-several`), un modelo de texto (`autoops.question-parts.split-model`) escribe las partes.
   Cada parte (3 como mucho; lo que sobra va junto en la última) recorre el bucle entero por su cuenta, con 3 a 5 fragmentos en la primera
   vuelta, y `RagService` junta lo encontrado por turnos, sin repetir y hasta `k-max`. Si falta cualquiera de los dos modelos, la pregunta se busca entera.
4. **Calificador + bucle correctivo** (`DecisionGrader`, ADR-020) — `gemini-decision-1` dice, en una llamada, la probabilidad de que los fragmentos contesten a la
   pregunta. La confianza es `0,7 × esa probabilidad + 0,3 × la mejor nota del reordenador`; si no pasa de 0,7 y quedan iteraciones, **reformula** la consulta **y sube
   el `k`** a la vez, y reintenta con `retrieve`, que **fusiona** (RRF) los candidatos nuevos con los de vueltas anteriores, deduplicados, para no perder un
   fragmento bueno que no vuelva a salir en el nuevo top-k. En la última vuelta solo cuenta la probabilidad (`min-answer`, 0,5): la nota nunca basta para avisar ni para negarse.
   Si el modelo falla o no tiene cuota, califica el LLM como antes (`crag_grade.txt`), que también reintenta si la mejor nota no llega a 0,65 (`min-decision-score`).
5. **Auto-merging de sección** (`expand`) — los fragmentos confirmados se amplían a su sección completa o, si es muy grande, a sus
   vecinos dentro de ella (§3.2), nunca al documento entero.
6. **Confianza explícita** — `RagService` deriva `high | medium | low | none` de la cobertura final y la
   devuelve junto a los fragmentos. Con `none`, el chat responde que la documentación no lo cubre **sin llamar
   al LLM**: abstenerse es una decisión del código.
7. **Citas puestas por el código** (`Citations`) — cada fragmento llega al redactor con un número y su ruta, que dice de qué
   proyecto es. El modelo cita el número y el código lo cambia por el documento: no puede inventar un título ni una ruta, y un
   número que no existe se borra. La respuesta es siempre en español.
8. **Juez de la respuesta** (`AnswerJudge`, solo en `/search`) — `gemini-decision-1` lee la respuesta ya escrita y los mismos fragmentos que leyó
   el redactor, y contesta en una sola llamada dos preguntas: si todo sale de ellos y si resuelve entero lo que se preguntaba. Lo que tiene claro se queda ahí: suspende por debajo de
   0,7 en la primera y de 0,3 en la segunda, y aprueba desde 0,9 y 0,93. En medio (`support-doubt` y `answers-doubt`) decide `gemini-decision-2`, con cortes de 0,3 y 0,5. Si este falla, decide el primero con
   0,7 y 0,4; si falla el primero, juzga el segundo solo (`autoops.answer-judge`). Al suspender, la confianza baja a `low` y `/search` dice por cuál de las dos fue (`doubt`). Nunca cambia ni bloquea la respuesta, y si fallan los dos la confianza se queda como
   estaba (ADR-018). Si la búsqueda separó la pregunta en partes, la misma llamada, con la pregunta entera, añade una pregunta por parte; la peor decide si contesta, con los mismos cortes.

> **HyDE evaluado y descartado (2026-06-28):** generar una respuesta hipotética con el LLM y embeberla en vez
> de la consulta exigiría separar el texto que se embebe del texto que se usa para BM25/reranking, pero
> `DocRetriever.candidates(query, k)` (y `WeaviateGateway` por debajo) usan la misma cadena `query` para
> ambos. Forzarlo habría significado tocar esa pieza central solo para esta exploración de coste/beneficio
> incierto sobre este corpus; se documenta el hallazgo y no se implementa.

### 3.1 El estado del subgrafo

```java
public class CragState extends AgentState {

    public String query();                   // consulta original
    public String currentQuery();            // la reformulada en los reintentos (por defecto, la original)
    public List<String> searches();          // lo que busca retrieve: la reescrita en español y en inglés
    public int k();                          // sube en cada reintento (kStep, tope kMax)
    public List<DocChunk> candidates();      // candidatos vigentes (tras grade, solo los no descartados)
    public List<DocChunk> rawCandidates();   // top-k antes de calificar; respaldo si nada es relevante
    public List<Coverage> coverage();        // COVERED | PARTIAL | NOT_COVERED por parte de la pregunta
    public List<String> missingParts();      // las partes sin cubrir, que guían la reformulación
    public double bestScore();               // de la búsqueda; solo para logs
    public Map<String, Double> scores();     // P(sí) de gemini-decision-2 por fragmento, para la pregunta original
    public double decisionScore();           // la mejor de esta vuelta; NaN si no ordenó gemini-decision-2
    public boolean accepted();               // una vuelta anterior ya lo dio todo por cubierto
    public boolean sufficient();
    public boolean confident();              // no merece la pena otra búsqueda
    public int iterations();
}
```

### 3.2 Los nodos (resumen)

- **`translate`** — antes de la primera búsqueda traduce la pregunta al otro idioma, de español a inglés o de inglés a español
  (`rag_translate.txt`), para buscar las dos versiones (ADR-019). Usa su propio modelo (`autoops.translation.model`), sin reintentos: si falla,
  se queda sin cuota o la traducción es la propia pregunta, se busca solo una vez. Sin reranker no se ejecuta.
- **`retrieve`** — búsqueda híbrida de Weaviate (vector+BM25) sobre cada una de las `searches()`. Hace la primera vuelta y las de los reintentos (entra desde
  `rewrite`). **Fusiona** (RRF, deduplicando por fuente+sección+texto: `DocChunk` no tiene id propio) los
  resultados nuevos con los candidatos que ya hubiera en el estado en vez de sobreescribirlos, y con el reranker activo ordena
  el conjunto entero contra la pregunta original.
- **`topK`** — los candidatos llegan ya ordenados; este nodo recorta a `k` y
  guarda ese top-k también como `rawCandidates`.
- **`grade`** — pregunta a `gemini-decision-1` si los fragmentos contestan a la pregunta (`ANSWER`, `OTHER` o `NOTHING`). Con `ANSWER` por encima de 0,5 la
  parte queda `COVERED`; si no, `PARTIAL`, o `NOT_COVERED` cuando además no queda ningún fragmento útil. Se descartan solo los claramente inútiles: los que el
  reordenador puntuó por debajo de 0,02 (`min-chunk-score`), y ninguno si todos lo están pero el modelo ve la respuesta. Si no ordenó `gemini-decision-2` no hay notas: decide
  la probabilidad sola y se conservan todos. Si la llamada falla, califica el **LLM interno** (prompt `crag_grade.txt`, un `GradeResult` con un veredicto por
  fragmento y la cobertura de cada parte): un veredicto ausente se trata como `INSUFFICIENT` y ninguna parte queda mejor cubierta que el mejor fragmento.
  **Solo la última vuelta filtra de verdad** `candidates` (los descartados nunca llegan a `AnswerComposer`): en las intermedias se conservan todos, para que un
  fragmento mal calificado una vez se reevalúe en el reintento. Lo que ya se había aceptado se conserva: si el reintento encuentra otra respuesta completa, van las
  dos; si no la encuentra, o falla la búsqueda o el calificador, queda la aceptada. Lo mismo con una respuesta parcial: una vuelta posterior que no da por cubierta
  ninguna parte, ni en parte, no la borra.
- **`expand`** — solo si `sufficient`. Aplica **auto-merging acotado a la sección** (patrón
  Parent-Document/Auto-Merging): agrupa los fragmentos por `(docId, section)` y decide por grupo de forma
  **determinista y sin consultar**, usando `sectionChars` (el tamaño de la sección, que ya viaja con cada
  `DocChunk` desde la ingesta). Una sola regla: si la sección cabe (`MAX_SECTION_CHARS` = 8000, unos 2.000 tokens) vuelve
  entera; si es mayor, vuelve cada acierto con sus vecinos ±`NEIGHBOUR_RADIUS` (=1) **acotados a la sección**
  (`DocRetriever.neighboursInSection`, fetch dirigido por rango de `order`), unidos en su orden y sin repetir. Solo se
  consulta Weaviate con lookups filtrados por índice, no búsquedas semánticas. No actúa si `grade` no dio el visto bueno.
- **`rewrite`** — usa el **LLM interno** (prompt `crag_rewrite.txt`) para reformular la consulta, una
  sola llamada por reintento que devuelve la misma pregunta en dos líneas, en español y en inglés (recibe las partes sin cubrir y los
  títulos de las secciones ya leídas, para usar su vocabulario sin añadir temas). `retrieve` busca las dos y el reranker ordena todo
  contra la pregunta original (ADR-017). Además **aumenta `k`**
  (`kStep` por vuelta, tope `kMax`): cada reintento mira más lejos en el ranking, no solo cambia las palabras.

### 3.2bis Fusión de listas (RRF)

`retrieve` junta lo que ya había con lo que trae cada búsqueda mediante **Reciprocal Rank Fusion** (`RrfFusion`,
constante `k=60` del paper de Cormack et al.): suma `1 / (60 + rango)` por cada lista en la que aparece un fragmento,
deduplicado por contenido porque no tiene id propio, y ordena por esa puntuación. Con el reranker activo, el orden
final lo decide él contra la pregunta original.

### 3.3 Construcción del grafo

```java
return new StateGraph<>(CragState::new)
        .addNode("translate",  node_async(translate))
        .addNode("retrieve",   node_async(new RetrieveNode(retriever, props)))
        .addNode("topK",       node_async(new TopKNode()))
        .addNode("grade",      node_async(grade))
        .addNode("expand",     node_async(new ExpandNode(retriever)))
        .addNode("rewrite",    node_async(rewrite))

        .addEdge(START, props.rerankCandidates() > 0 ? "translate" : "retrieve")
        .addEdge("translate", "retrieve")
        .addEdge("retrieve", "topK")
        .addEdge("topK", "grade")

        // El tope de iteraciones vive en la arista: el grafo termina diga lo que diga el calificador.
        .addConditionalEdges("grade",
                edge_async(s -> {
                    if (s.ungraded()) return "ok";
                    if (s.sufficient() && s.confident()) return "ok";
                    if (s.iterations() >= props.maxIterations()) return "ok";
                    return "retry";
                }),
                EdgeMappings.builder().to("expand", "ok").to("rewrite", "retry").build())

        .addEdge("expand", END)
        .addEdge("rewrite", "retrieve")
        .compile();
```

El grafo se compila de forma perezosa (la primera búsqueda), para no exigir la clave del modelo al arrancar.

Puntos finos:

- **El tope de iteraciones vive en el edge**, no en los nodos: el grafo garantiza la terminación.
- La decisión del edge es **pura** (solo lee el estado) → trivial de testear con
  un `ChatModel` falso.
- Si la cobertura no llega a ser completa al agotar las iteraciones, se devuelve **lo que haya**: los fragmentos
  confirmados o, si ninguno lo es, los mejores candidatos descartados (`RagResult.evidence()`); la respuesta
  marca `confidence` `medium`/`low`/`none` para que el cliente lo tenga en cuenta. En ese caso `expand` no
  actúa: no hay fragmentos confirmados que ampliar.

## 4. El chat reutiliza el mismo núcleo

El endpoint `POST /search` (front secundario) llama al **mismo** `RagService` y añade un paso de redacción con
el LLM interno, que redacta siempre la mejor respuesta que permitan los fragmentos, sin salirse de ellos (ADR-018). La tool MCP
`search_docs`, en cambio, **no redacta**: devuelve los chunks y deja que el cliente MCP redacte.

## 5. Testing

| Nivel | Qué se prueba | Cómo |
|---|---|---|
| Unitario (mapeo K8s) | `K8sInspectionService.toDiagnosis`/`toPodStatus`/`toDescription` (estáticos, puros) | Objetos `Pod` de fixture construidos a mano con el builder de fabric8 (`PodBuilder`); sin cliente ni clúster real (`K8sInspectionMappingTest`). |
| Unitario (`query_logs`) | Construcción de LogQL, resolución de la ventana de tiempo, aplanado de la respuesta de Loki, escapado/variables de la URI | Métodos `static` puros de `LokiGateway` + `MockRestServiceServer` (`LokiGatewayTest`). |
| Unitario (nodos CRAG) | `rewrite`, `grade` y el resto de nodos aislados | `DocRetriever` y `ChatModel` falsos; aserciones sobre el delta de estado (`RewriteNodeTest`, `GradeNodeTest`). |
| Integración (CRAG) | El bucle converge, escala `k` y termina; los fragmentos buenos sobreviven a los reintentos; auto-merging de sección en `expand`; las dos líneas de la reescritura se buscan y se fusionan con RRF; trazas por nodo | Retrievers programados con lotes de relevancia mixta (`CragLoopTest`, `CragTracingTest`). |
| Unitario (ingesta y fuentes) | `Chunker` (heading+recursivo, núcleo + `sectionChars`), `GitHubMarkdownSource` (permalink sin red), `GitHubGateway`, `IngestionService`, esquema de Weaviate | Fixtures en memoria y servidores simulados (`IngestionChunkingTest`, `IngestionServiceTest`, `GitHubMarkdownSourceTest`, `GitHubGatewayTest`, `WeaviateGatewayTest`). |
| Chat y seguridad | `/search` (validación, límite global de peticiones, 429/503), `AnswerComposer`, `AnswerJudge`, filtro de token de `/admin` y `/mcp`, carga de prompts, `CharsetGuard` | `SearchControllerTest`, `SearchEndpointTest` (429 sin llamar al LLM, 503 si el modelo falla o agota la cuota), `SearchRateLimiterTest`, `AnswerComposerTest`, `AnswerJudgeTest`, `AdminTokenFilterTest`, `PromptLoaderTest`, `CharsetGuardTest`. |
| Contexto Spring | El contexto arranca y registra las nueve tools MCP | `ApplicationContextTest` (`@SpringBootTest`: solo corre en Linux en este entorno, vía `scripts/verify-in-docker.sh`). |
| Evaluación (opt-in) | hit@k, MRR, abstención y seguridad del RAG contra el modelo y un Weaviate reales | `RagEvalTest` (`RAG_EVAL=true`); `RagGoldenSetTest` valida el set sin red en cada build. |

El build no necesita un LLM real, un clúster real ni Weaviate/Loki reales: todo se prueba con dobles de prueba.
