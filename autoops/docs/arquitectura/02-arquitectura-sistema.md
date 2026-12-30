# 02 — Arquitectura del sistema

## 1. Componentes y responsabilidades

AutoOps es **una sola aplicación Spring Boot** (`autoops-mcp`) con dos *fronts* sobre un **núcleo RAG
compartido**, más el servicio de inspección de Kubernetes. No hay gateway, ni frontend de copiloto, ni base de
datos relacional de historial: todo eso era del diseño anterior y se elimina.

### Capa MCP (Spring AI MCP Server)

El front principal. Publica las **tools** que consume el cliente MCP (Claude Code, Copilot):

- Expone como tools MCP los beans Java anotados con `@Tool` (catálogo completo en [03-tools-mcp.md](03-tools-mcp.md)).
- **Transporte**: **Streamable HTTP** (Spring AI 2.0, con keep-alive de 20 s), tanto desplegado como en local
  (`:8080/mcp`). El starter sin WebMVC permitiría stdio, pero no está configurado.
- **Autenticación**: el endpoint `/mcp` exige la cabecera `X-MCP-Token`
  (`AUTOOPS_MCP_TOKEN`); sin token configurado el endpoint queda cerrado (401), también en local.
- No contiene lógica de negocio: cada tool delega en el núcleo RAG o en el servicio K8s.

### Núcleo RAG (LangChain4j + Weaviate + CRAG)

El cerebro de recuperación, compartido por la tool `search_docs` y por el chat:

- **Ingesta multi-fuente**: cada `DocumentSource` (markdown local, repositorio de GitHub, Wiki.js) aporta `SourceDocument`s →
  el `Chunker` los trocea (heading + recursivo; cada chunk almacena su núcleo + `sectionChars`) → embeddings →
  Weaviate (ver ADR-010/011).
- **Recuperación avanzada**: búsqueda **híbrida** (vector + keyword) + **bucle correctivo
  CRAG** (califica la relevancia por fragmento y la cobertura de cada subpregunta; si es floja, o la mejor nota del reordenador es baja, busca por separado lo que falta de una pregunta compuesta o reformula la consulta, y reintenta). `gemini-decision-2` decide el orden, con un cross-encoder propio (Horizon small) de respaldo; las variantes de la consulta existen, apagadas por defecto. El ciclo se modela
  con **LangGraph4j** (ver [03-tools-mcp.md](03-tools-mcp.md) §3).

### Servicio Kubernetes (read-only, fabric8)

Inspección del clúster para las tools de diagnóstico:

- Cliente fabric8 que, dentro del clúster, usa el **ServiceAccount read-only** del pod (RBAC de la guía de
  infraestructura `02`); en local usa el `kubeconfig`.
- Compone **dossiers deterministas** (estado + eventos + logs + reinicios). El LLM **no** decide qué llamadas
  hacer: la tool reúne datos fijos y es el **cliente MCP** quien razona.

### Servicio de observabilidad (Loki)

Logs agregados, complemento de `pod_logs` (que solo ve el pod actual):

- `LokiGateway` (`io.github.mikel0ne.autoops.observability`) habla por HTTP plano (`RestClient` de Spring, sin SDK
  dedicado) con la API `query_range` de **Loki**, compartido en el namespace `observability` (guía de
  infraestructura `07-setup-observability.sh`).
- Construye la query LogQL a partir de filtros estructurados (namespace/pod/contenedor/texto) y resuelve la
  ventana temporal (`windowMinutes` o `from`/`to` ISO-8601 con milisegundos, para correlacionar instantes
  concretos entre servicios). Aplana y ordena cronológicamente la respuesta a `LogEntry`.

### Chat de búsqueda (front secundario)

Una **UI mínima estática** + un endpoint REST `POST /search` que reutiliza el **mismo núcleo RAG** y añade un
paso de **redacción con LLM** para responder en lenguaje natural. Solo documentación (no K8s). **Sin** JWT,
historial ni auditoría: es deliberadamente fino para no recrear un copiloto. Como cada consulta cuesta varias
llamadas al LLM y no hay autenticación, `SearchRateLimiter` limita `/search` con un contador **global** en
memoria (`autoops.search.max-requests-per-minute`, 30 por defecto; 429 al superarlo): solo vale con una réplica.

### Weaviate

Base vectorial única para el RAG (embeddings + búsqueda híbrida). Sustituye a PostgreSQL/pgvector
del diseño anterior. DDL/esquema en [05-contratos-api-datos.md](05-contratos-api-datos.md) §3 y despliegue en la
guía de infraestructura `03-weaviate.md`.

## 2. Diagrama de componentes

```mermaid
flowchart TB
    CC[Claude Code / Copilot<br/>cliente MCP]
    BR((Navegador))
    CC -->|MCP Streamable HTTP · autoops.local/mcp| MCP
    BR -->|HTTPS autoops.local/| CHAT

    subgraph POD["autoops-mcp · Spring Boot :8080"]
        MCP[Capa MCP<br/>Spring AI · @Tool]
        CHAT[Chat REST<br/>+ SPA Angular]
        RAG[Núcleo RAG<br/>LangChain4j + CRAG]
        K8S[K8sInspectionService<br/>fabric8]
        OBS[LokiGateway<br/>observabilidad]
        MCP --> RAG
        MCP --> K8S
        MCP --> OBS
        CHAT --> RAG
    end

    RAG -->|HTTP/gRPC, cliente raw io.weaviate:client| WV[(Weaviate)]
    RAG -->|EmbeddingModel · ChatModel interno| LLM[Proveedor LLM<br/>default Gemini]
    K8S -->|ServiceAccount read-only| KAPI[Kubernetes API Server]
    OBS -->|HTTP query_range| LK[(Loki)]
```

Reglas de dependencia: `MCP/Chat → {RAG, K8s, Observabilidad} → {Weaviate, LLM, API K8s, Loki}`. Nunca al revés.

## 3. Decisiones de arquitectura (ADRs)

Versión en inglés: [`../adr.md`](../adr.md); al cambiar una decisión, actualizar las dos.

### ADR-001 — El producto es un servidor MCP, no un copiloto

- **Contexto:** un diseño previo proponía un copiloto cerrado (frontend Angular + gateway con JWT/historial +
  un agente LangGraph4j con router y un ciclo de generar/validar YAML). El objetivo real es **usarlo desde
  Claude Code / GitHub Copilot** para depurar runtime.
- **Decisión:** construir un **servidor MCP** que expone tools; el razonamiento y la UI los aporta el cliente.
- **Consecuencias:** desaparecen el frontend de copiloto, el gateway, el router/grafo conversacional y el ciclo
  de YAML. El producto es reutilizable por cualquier cliente MCP y mucho más pequeño de operar.

### ADR-002 — Una sola app con dos fronts sobre un núcleo RAG compartido

- **Decisión:** un único Spring Boot expone el MCP (front principal) y un chat de búsqueda (front secundario),
  ambos sobre el mismo `RagService`. Las tools de K8s/logs son solo MCP.
- **Razones:** evita duplicar la lógica de RAG; el chat aporta una vía de uso sin cliente MCP (demos, usuarios
  sin Claude Code) a coste casi nulo.
- **Consecuencias:** el chat necesita un LLM de **redacción** server-side (la tool MCP no redacta). Disciplina:
  el chat se mantiene fino, sin JWT/historial/auditoría.

### ADR-003 — Proveedor LLM/embeddings abstraído; por defecto Gemini

- **Decisión:** el código depende de las interfaces `EmbeddingModel`/`ChatModel` de LangChain4j; el proveedor
  es configuración (`autoops.llm.provider`, default `gemini`). Detalle en [06-abstraccion-llm.md](06-abstraccion-llm.md).
- **Razones:** Gemini (AI Studio) tiene capa gratuita → coste cero; la abstracción desacopla del vendor.

### ADR-004 — Spring AI para el protocolo MCP; LangChain4j para el RAG

- **Contexto:** ni LangChain4j (Java) ni LangChain (Python) construyen *servidores* MCP: su módulo MCP es de
  cliente. El servidor se hace con un SDK de MCP dedicado.
- **Decisión:** **Spring AI MCP Server** (que envuelve el MCP Java SDK oficial) publica los `@Tool`; LangChain4j
  se usa **dentro** de las tools como motor de RAG (`EmbeddingModel`, `ChatModel`, retrieval).
- **Consecuencias:** dos librerías con roles claros y sin solape; ambas conviven en el mismo proyecto Spring.

### ADR-005 — Weaviate como vector store (no pgvector), con cliente raw en vez de `WeaviateEmbeddingStore`

- **Decisión:** los embeddings y la búsqueda viven en **Weaviate**, no en PostgreSQL/pgvector. El acceso
  (`WeaviateGateway`) usa el **cliente Java oficial `io.weaviate:client`** (traído transitivamente por la
  dependencia `langchain4j-weaviate`), no el `WeaviateEmbeddingStore` de LangChain4j.
- **Razones:** Weaviate ofrece **búsqueda híbrida (BM25 + vector)** de fábrica, justo lo que exige el "RAG
  avanzado" — pero `WeaviateEmbeddingStore` **no la expone**, solo búsqueda vectorial simple: hace falta el
  cliente raw. Su módulo de reranking se usó al principio y se quitó (doc 03 §3). Al no haber gateway, tampoco hay historial relacional que justifique PostgreSQL.
- **Consecuencias:** una pieza de infraestructura nueva (Weaviate) en lugar de PostgreSQL; el código de acceso
  (`WeaviateGateway`) es más manual (construye la query GraphQL a mano) a cambio de usar las capacidades
  avanzadas reales de Weaviate.

### ADR-006 — Acceso de solo lectura al clúster

- **Decisión:** RBAC estrictamente read-only (sin Secrets) y ninguna tool de escritura.
- **Razones:** gestión del riesgo: AutoOps puede equivocarse *describiendo*, pero no puede romper nada. Es el
  argumento de confianza del proyecto.

### ADR-007 — RAG correctivo (CRAG) con subgrafo LangGraph4j

- **Decisión:** `search_docs` no hace una sola búsqueda: corre un **bucle** recuperar → calificar → (si flojo)
  reformular/expandir → reintentar, acotado a N vueltas. Es un flujo **cíclico**, así que se implementa con
  **LangGraph4j** (la regla del repo aplica aquí, a diferencia del desaparecido ciclo de YAML).
- **Razones:** el usuario quiere un RAG que **valide si los resultados son buenos** y reaccione. La calificación
  la hace el LLM interno (juzga si los chunks responden a la pregunta; el score crudo del reranker/híbrido no
  es un proxy fiable, así que no decide por sí solo); la reformulación también usa el LLM interno, y cada
  reintento además **amplía `k`** y los candidatos de la búsqueda (10, 20 y 30). Una nota baja de `gemini-decision-2` también
  provoca un reintento (ADR-016).
- **Consecuencias:** el servidor incorpora un LLM pequeño de uso **interno** (calificar/reformular), distinto
  del razonamiento del cliente.

### ADR-008 — Transporte MCP Streamable HTTP

- **Decisión:** AutoOps expone MCP por **Streamable HTTP** (Spring AI 2.0 / Spring Boot 4.1; necesita correr
  en el clúster para usar el ServiceAccount de lectura). En local se usa el mismo transporte en `:8080/mcp`.
- **Historia:** la primera versión desplegada usaba el transporte **SSE legacy** (Spring AI 1.0.0). Sin
  keep-alive, los clientes basados en Node/undici (Claude Code, Copilot en VS Code/IntelliJ) cortaban la
  conexión a los ~5 min de inactividad (`-32001 Request timed out`) y había que reiniciar el cliente a mano.
  Se migró a Streamable HTTP (`streamable-http.keep-alive-interval: 20s`) como fix de la causa raíz, no como
  parche.
- **Consecuencias:** el Ingress enruta el endpoint `/mcp`; el cliente MCP se configura con la URL y la cabecera
  `X-MCP-Token` (el `.mcp.json` del repo la toma de la variable de entorno `AUTOOPS_MCP_TOKEN`; ver
  [07-roadmap-implementacion.md](07-roadmap-implementacion.md) §F4 y la guía de infraestructura `06`). El token
  protege `/mcp` y es obligatorio en el despliegue; `/search` sigue sin autenticación (demo local).

### ADR-009 — Logs agregados vía Loki (`query_logs`), complemento de `pod_logs`

- **Contexto:** `pod_logs` (fabric8) solo ve el log en vivo del pod actual, equivalente a `kubectl logs`; no
  hay forma de correlacionar eventos entre varios pods/namespaces en una ventana de tiempo. Loki ya recibía los
  logs de todo el clúster (Promtail, ver guía de infraestructura `07-setup-observability.sh`), pero solo era
  útil para un humano mirando Grafana — el cliente MCP no podía consultarlo.
- **Decisión:** nueva tool `query_logs` (`LokiGateway` + `LokiProperties` en `io.github.mikel0ne.autoops.observability`, y
  `ObservabilityTools` en `tools`) que llama a `/loki/api/v1/query_range` con una query LogQL construida a partir de
  filtros estructurados. La ventana temporal admite `windowMinutes` (relativa) o `from`/`to` en ISO-8601
  con milisegundos, para acotar a un instante muy concreto al correlacionar llamadas entre servicios.
- **Consecuencias:** primer cliente HTTP plano del proyecto (`RestClient` de Spring, sin SDK dedicado de Loki);
  el resto de integraciones (Weaviate, fabric8) usan su propio SDK. RBAC sin cambios: Loki no expone más que
  logs ya agregados por Promtail, ningún acceso nuevo al clúster.

### ADR-010 — Ingesta multi-fuente, chunking híbrido y ventana de vecinos (sentence-window)

> **Nota:** el punto 3 (ventana de vecinos horneada en ingesta) quedó **superseded por ADR-011**: el contexto
> extra ya no se almacena por chunk, se resuelve en consulta con auto-merging de sección. El resto del ADR
> (abstracción de origen, chunking híbrido, metadatos, `taskType`) sigue vigente.

- **Contexto:** la ingesta solo leía `corpus/*.md` local, con cuatro metadatos (`texto`, `fuente`, `seccion`,
  `orden`) y un único texto que a la vez se embebía y se almacenaba. No había forma de traer documentación
  desde un repositorio Git, ni de citar con título/URL, ni de dar al LLM redactor más contexto que el propio
  fragmento recuperado.
- **Decisión:**
  1. **Abstracción de origen** (`io.github.mikel0ne.autoops.rag.source.DocumentSource`): Spring inyecta `List<DocumentSource>`;
     cada una emite `SourceDocument`. `LocalMarkdownSource` (carpeta local) y `GitHubMarkdownSource` (lee el repo
     por la API de GitHub, sin clonar, y construye el permalink a la rama indicada o a la predeterminada)
     están implementadas. `WikiJsSource` ingesta páginas de Wiki.js (wiki self-hosted, ver
     infra/INFRA.md §7) vía su API GraphQL — sustituye al stub `ConfluenceSource` (ya retirado), que dejaba la abstracción
     lista pero sin una instancia real contra la que tirar.
  2. **Chunking híbrido** (`Chunker`, estático y puro): parte por encabezado (mantiene el breadcrumb completo,
     p. ej. `Operación > Probes > Readiness`, como metadato `section`) y, dentro de cada sección, empaqueta
     párrafos hasta un tamaño objetivo; si un párrafo solo ya excede ese tamaño, lo subdivide con el splitter
     recursivo de LangChain4j en vez de emitir un chunk gigante.
  3. **Ventana de vecinos (sentence-window):** se separa el texto que se **embebe** (el núcleo: el fragmento
     en sí, pequeño y limpio → afina el match) del que se **almacena y se cita** (`text`: núcleo + el chunk
     anterior + el siguiente del mismo documento → más contexto para el LLM redactor). Es gratis aquí porque
     Weaviate tiene `vectorizer: none` (AutoOps calcula el vector a mano, ver ADR-005): basta con `embedAll`
     sobre el núcleo e insertar `text`.
  4. **Metadatos ampliados:** `title`, `url` (con ancla a la sección), `origin` (`markdown-local`|`git`|`wikijs`),
     `docId` (documento padre) y `hash` (SHA-256 del núcleo, para una futura ingesta incremental) — esquema en
     [05-contratos-api-datos.md](05-contratos-api-datos.md) §4.
  5. **`taskType` distinto en indexar vs consultar:** `GeminiModelConfig` expone dos beans `EmbeddingModel`
     (`RETRIEVAL_DOCUMENT` al indexar, `RETRIEVAL_QUERY` al buscar — detalle en
     [06-abstraccion-llm.md](06-abstraccion-llm.md) §1/§3). **Superado:** a `gemini-embedding-2` no se le manda `taskType`:
     lee la tarea en el propio texto (`EmbeddingInput`, [ADR-016](../adr.md)).
- **Decisión explícita fuera de alcance:** leer el **código fuente** de un servicio (para diagnóstico cuando
  el error viene de "su" repo) **no** entra en esta ingesta. Prosa y código se trocean distinto, el embedding
  de prosa rinde peor sobre código, y sobre todo el diagnóstico quiere el código **tal y como está desplegado
  ahora** (el SHA en producción), no una copia pre-embebida que envejece. Si se necesita, será una tool MCP
  bajo demanda (mismo patrón que `K8sInspectionService`/`LokiGateway`: leer en vivo, no indexar), no parte del
  RAG de documentación.
- **Consecuencias:** cambio de esquema en Weaviate → cualquier despliegue de esto exige **reindexar desde
  cero** (`POST /admin/vectorstore/drop` + `POST /admin/ingest` + `POST /admin/ingest/git?url=...`, con la cabecera
  `X-Admin-Token`, o directamente `infra/scripts/ingest-autoops.sh --reset`) tras desplegar la versión nueva con `deploy.sh`.

### ADR-011 — Contexto en consulta: auto-merging de sección en vez de ventana de vecinos

- **Contexto:** la ventana de vecinos de ADR-010 horneaba en cada chunk el texto del núcleo anterior y el
  siguiente. Eso traía tres problemas: el texto se almacenaba ~3× (cada núcleo aparecía en su chunk y en los de
  sus dos vecinos), los vecinos se cogían por `orden` de documento y **cruzaban fronteras de sección** (bleed de
  contexto), y `grade` evaluaba la relevancia sobre el texto ventaneado (un núcleo podía parecer relevante por
  culpa de un vecino de otra sección). Además, el nodo `expand` decidía ampliar por un umbral de caracteres
  arbitrario (~400) y lo hacía al **documento completo**, cuyo método devolvía las ventanas solapadas (cada
  núcleo ~3 veces en el contexto del redactor).
- **Decisión:**
  1. **Se elimina la ventana horneada:** cada chunk embebe y almacena el mismo texto (el núcleo). El `Chunker`
     deja de calcular `conVentanaDeVecinos`.
  2. **Metadato de jerarquía:** en ingesta se estampa `sectionChars` (tamaño total de la sección) en cada chunk,
     para que el bucle CRAG decida la expansión **sin consultar**.
  3. **Auto-merging de sección en `expand`** (patrón Parent-Document/Auto-Merging, doc 03 §3.2): los fragmentos
     relevantes se agrupan por `(docId, section)` y, si `sectionChars` no pasa de 8.000, se
     fusionan a la **sección** (no al documento) vía `DocRetriever.fullSection(docId, section)`, uniendo los
     núcleos sin solape; de una sección mayor vuelve cada acierto con sus vecinos. `documentoCompleto` se retira.
- **Consecuencias:** cambio de esquema (campo `sectionChars`) **y** de qué texto se almacena (núcleo, no ventana)
  → **reindexar desde cero** (mismo procedimiento que ADR-010). A cambio: sin duplicación de texto, sin bleed
  entre secciones, `grade` juzga el núcleo limpio, y la expansión es determinista y acotada a la sección.

## 4. Atributos de calidad y cómo se abordan

| Atributo | Mecanismo |
|---|---|
| Fiabilidad de la recuperación | Híbrido + bucle correctivo CRAG con tope de iteraciones |
| Seguridad | Lista de namespaces permitidos en código, credenciales tapadas y logs marcados como datos no fiables ([modelo de amenazas](../threat-model.md)); RBAC read-only sin Secrets; ninguna tool de escritura; el clúster no puede ser modificado; `/mcp` con `X-MCP-Token` y `/admin/*` con `X-Admin-Token` |
| Evolución | Proveedor LLM/embeddings intercambiable (config); tools como beans `@Tool` enchufables |
| Reutilización | Es un MCP estándar: cualquier cliente MCP lo aprovecha sin UI propia |
| Trazabilidad | Logs por tool y por iteración del bucle CRAG |
| Coste | Gemini capa gratuita; Weaviate y K8s en local |
