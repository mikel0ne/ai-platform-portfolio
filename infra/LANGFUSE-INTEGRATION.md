# Langfuse integration

How the backends (`autoops/backend`, `l1-copilot/backend`) report LLM traces and scores to the
self-hosted Langfuse of the cluster (`infra/INFRA.md`, section 8). Disabled by default: with
`<project>.langfuse.enabled=false` the injected `Tracer` is a no-op and nothing is exported.

## 1. Approach

Plain **OpenTelemetry Java SDK** (no Spring starter, no Micrometer), OTLP/HTTP protobuf exporter,
and spans created by hand at three hooks:

| Hook | Produces |
|------|----------|
| LangChain4j `ChatModelListener` (set with `.listeners(...)` on the model builder) | one `generation` per real model call |
| LangGraph4j `NodeHook.WrapCall` (registered before compiling the graph) | one span per graph node |
| Entry-point code (`LangfuseTracing.root`) | the root span, i.e. the trace |

Scores have no OTLP mapping, so a small gateway (`LangfuseScoreGateway`) posts them to Langfuse.

The Spring-free parts (`LangfuseChatModelListener`, `LangfuseCacheHitTracer`, `LangfuseAttributes`) live in the
`platform-commons` library shared by both backends; each app keeps its Spring-bound classes (properties, tracing
config, score gateway, and the node hook or turn tracer).

Why not the alternatives: Micrometer/Spring Boot OTel starters only instrument Spring AI `ChatModel`
(neither backend calls the LLM through it), change between Spring Boot major versions, and clash with this
setup; the Java agent gives HTTP spans but no prompts, tokens or verdicts. **Do not add
`micrometer-tracing-bridge-otel`, `opentelemetry-spring-boot-starter` or `spring-boot-starter-opentelemetry`.**

## 2. OTLP endpoint and attributes

| What | Value |
|------|-------|
| Traces URL | `<host>/api/public/otel/v1/traces` (the exporter does not append `/v1/traces`; the code does) |
| Protocol | OTLP over HTTP (protobuf). gRPC is **not** supported |
| Auth | `Authorization: Basic base64(<public key>:<secret key>)` of the Langfuse project |
| Extra header | `x-langfuse-ingestion-version: 4`; without it data can take up to 10 min to show up |

Attributes Langfuse maps (anything else lands in a non-filterable `metadata.attributes`, so filterable
data goes under `langfuse.trace.metadata.*` / `langfuse.observation.metadata.*`):

- Trace: `langfuse.trace.name`, `langfuse.session.id`, `langfuse.user.id`, `langfuse.trace.tags`,
  `langfuse.environment`, `langfuse.release`.
- Observation: `langfuse.observation.type` (`span|generation|chain|tool|retriever|agent|...`),
  `.level`, `.status_message`, `.input`, `.output`, `.model.name`, `.model.parameters` (JSON string),
  `.usage_details` (JSON string), `.cost_details`.
- In v4 the trace input/output is the root span's.

## 3. Dependencies

`io.opentelemetry:opentelemetry-bom:1.68.0` imported in `dependencyManagement`, plus
`opentelemetry-sdk`, `opentelemetry-exporter-otlp` and (test) `opentelemetry-sdk-testing`. No
`opentelemetry-sdk-extension-autoconfigure` (the Basic header is built from the two keys) and no
`semconv` constants (the `gen_ai.*` ones are in the alpha `-incubating` artifact).

## 4. Scores and Langfuse 4.83.0 in `events_only` mode

This Langfuse runs in `events_only` write mode. Verified against the cluster:

- `POST /api/public/scores` (and the v1 read endpoints `/traces`, `/observations`, `/metrics`) answer **404**.
- Scores are written with **`POST /api/public/ingestion`**, a batch of `score-create` events:
  `{"batch":[{"id":<uuid>,"type":"score-create","timestamp":<ISO, millis>,"body":{...}}]}`.
- The event `body` **must carry an `id`** (a UUID per score). Without it Langfuse answers `207` as if
  everything went fine and silently drops the score. Always inspect the `errors` list of the 207 body.
- `BOOLEAN` scores take `1`/`0` (not a JSON boolean) with an explicit `dataType`.
- Reads are `GET /api/public/v3/scores` and `GET /api/public/v2/observations`.
- The JDK `HttpClient` sends `Upgrade: h2c` on plain HTTP and Langfuse answers by closing the
  connection. Force **HTTP/1.1** on every client that talks to Langfuse's REST API.

Telemetry is best-effort: errors are logged at `warn` and never propagate to the request.

## 5. Configuration

Same block in both projects, with prefix `autoops.langfuse` / `copilot.langfuse`:

```yaml
langfuse:
  enabled: false                                   # only the k8s ConfigMap turns it on
  endpoint: http://langfuse.local/api/public/otel  # WITHOUT /v1/traces
  public-key: ${LANGFUSE_PUBLIC_KEY:}
  secret-key: ${LANGFUSE_SECRET_KEY:}
  environment: local
  release: "@project.version@"
  sample-ratio: 1.0
  capture-content: true                            # false: neither prompts nor answers leave the pod
```

Deployment wiring (`deploy.sh` creates one Secret key per variable, named like the variable, from
`infra/.env.local`; the chart maps it to the pod variable):

| | AutoOps | L1 Copilot |
|---|---------|-----------|
| `.env.local` variables | `LANGFUSE_AUTOOPS_PUBLIC_KEY` / `_SECRET_KEY` | `LANGFUSE_L1COPILOT_PUBLIC_KEY` / `_SECRET_KEY` |
| K8s Secret | `langfuse-api-keys` | `langfuse-api-keys` |
| Pod variables | `LANGFUSE_PUBLIC_KEY` / `LANGFUSE_SECRET_KEY` | same |
| ConfigMap | `AUTOOPS_LANGFUSE_ENABLED/ENDPOINT/ENVIRONMENT` | `COPILOT_LANGFUSE_*` |

In-cluster endpoint: `http://langfuse-web.langfuse.svc.cluster.local:3000/api/public/otel`.

## 6. AutoOps

A trace is one RAG query. Two entry points share `RagService.search`:

| Entry | Trace name | Root type |
|-------|-----------|-----------|
| MCP tool `search_docs` (`DocsTools`) | `search_docs` | `tool` |
| `POST /search` (`SearchController`) | `search` | `chain` |

```
search_docs | search                       root
├─ question-parts                         generation  QuestionSplitter; output = the probabilities of the decision model
├─ crag (one per part of the question)    chain       around cragGraph.invoke
│  ├─ <node> (one per graph node)         chain/span  NodeHook.WrapCall in CragGraph
│  │  ├─ gemini.chat                      generation  ChatModelListener
│  │  ├─ decision-grader                  generation  DecisionGrader, in `grade`; output = P(the chunks answer)
│  │  ├─ weaviate.candidates              retriever   WeaviateGateway
│  │  └─ rerank                           retriever   RerankingRetriever; metadata `reranker` = who ordered
│  └─ expand                              weaviate.fullSection / weaviate.neighboursInSection
└─ compose (only /search)                 chain       AnswerComposer
   ├─ gemini.chat                         generation
   └─ answer-judge                        generation  AnswerJudge; output = P(supported) y P(contesta), la de la peor parte si la pregunta pide varias cosas; dos si el primer modelo duda o falla
```

Root metadata: `confidence`, `iterations`, `k`, `parts`, `chunks`, `coverage`, `front`. Scores:
`rag_confidence` (`CATEGORICAL`) and `crag_iterations` (`NUMERIC`). The node hook assumes nodes run on
the calling thread (true for `node_async`); truly async nodes would need explicit context propagation.
The hook is registered in `CragGraph.build()`, not in the constructor, to keep the model lazy.

## 7. L1 Copilot

A trace is one chat turn: one call to `ConversationService.chat(userId, conversationId, message)`, i.e. one
`POST /api/copilot/chat`. The root span is named `chat.turn` and is created by `LangfuseTurnTracer`.

```
chat.turn                                   root (agent)
├─ <node> (one per graph node that runs)    span/tool/retriever   LangfuseNodeHook (NodeHook.WrapCall)
│  └─ gemini.chat                           generation            LangfuseChatModelListener
│  └─ gemini.chat (cache)                   generation            LangfuseCacheHitTracer, on a cache hit
│  └─ clef.decide                           generation            LangfuseDecisionTransport, one per call to Clef (gemini.decide for Gemini)
```

- **One span per node.** `LangfuseNodeHook` is registered in `SupportAgentGraph.build()` and wraps every
  node that actually runs (a turn only walks one branch). Node ids map to an observation type: `resolve_order`,
  `tracking`, `cancel_check`, `cancel_exec`, `return_check`, `return_exec` and `tickets` are `tool`; `faq` is
  `retriever`; the rest are plain `span`. As in AutoOps, the hook relies on nodes running on the calling thread.
- **One `generation` per real model call.** The listener is built per role in `ChatModelConfig.buildModel(role, ...)`, so
  every generation carries a `role` metadata entry and `cache=MISS`. Usage and model name come from the response.
- **The judge and the verifier are generations too**, with `role` = `safety-judge` or `verifier`: `clef.decide` on Clef,
  `gemini.decide` on Gemini Decision and `gemini.chat` on a Gemini chat fallback. Input is the prompt plus the turn, output the label probabilities, and the span length is the
  latency. A failed call, a timeout and each retry leave their own generation at level `ERROR`.
- **Cache hits are visible.** `CachingChatModel` calls `LangfuseCacheHitTracer`, which emits a `gemini.chat (cache)` generation with `cache=HIT`, zero
  tokens and cost `{"total":0}`: the hit consumed no quota and must not inflate the spend.
- **Session, user and intent on every span.** The root sets `langfuse.session.id` (the `conversationId`, the same
  id as the graph's thread) and `langfuse.user.id` (the user resolved from the bearer token) and puts them in OpenTelemetry baggage;
  `LangfuseTraceAttributesProcessor` copies them onto each child span because Langfuse v4 evaluates them per
  observation. For the same reason it stamps `langfuse.environment` on every span: without it the generations
  showed up as `default` while their root was `local`. The final `intent` is added as a tag next to `l1-copilot` and `agent`. All turns of a conversation
  therefore show up as one Langfuse Session, which is the only place the thread can be read (conversations live in
  a `BoundedMemorySaver`, in the pod's memory).
- **Root input/output.** Input is the user message; output is the reply after the `<thought>` blocks are stripped.
- **Root metadata:** `intent`, `awaiting`, `verdict`, `orderId`, `resolved`, `treatment`, `ordersShown`,
  `ticketsCreated`.

Scores, sent through `LangfuseScoreGateway` (see section 4):

| Name | `dataType` | Value |
|------|-----------|-------|
| `verify_verdict` | `CATEGORICAL` | `SURE`, `DOUBT` or `REJECT` (the final `state.verdict()`) |
| `safety_judge` | `NUMERIC` | probability of manipulation, when the judge gave one |
| `safety_outcome` | `CATEGORICAL` | `passed`, `blocked`, `failed` (no verdict: the turn is not processed), `skipped` (button, bare assent or judge off) or `flagged` (shadow mode). On every turn that ends; a turn cut short by a model outage has no scores |
| `resolved` | `BOOLEAN` | `1` / `0` from `state.resolved()` |

Tolerant verifier parsing: the verifier is split into a raw call (`RawVerifier`) and `ParsingVerifier`, which
runs `DecisionParser` on the output. The parser extracts the JSON object between the first `{` and the last `}`
(ignoring code fences), escapes raw control characters inside strings and requires a known verdict. Anything
unparseable degrades to `DOUBT` with a warning instead of failing the turn, so the `verify_verdict` score is
always defined.

**Router eval as an experiment.** `RouterEvalTest`, run with Langfuse enabled, upserts the golden set as the
dataset `l1-copilot-router-golden` (item id derived from the case input) and opens one `router.eval` trace per
case. In `events_only` mode Langfuse ignores `POST /api/public/dataset-run-items` for the Experiments view (the
call answers 200 and nothing shows), so the root carries the `langfuse.experiment.*` attributes of the official
SDK instead: experiment id (SHA-256 of project, dataset and run name, as the Python SDK derives it), name,
dataset id, item id, expected output and item metadata. They travel in baggage and
`LangfuseTraceAttributesProcessor` copies them onto the `gemini.chat` generation, so its cost counts for the
experiment. Each trace gets the `router_accuracy` and `router_guarded_accuracy` scores as numeric 100 or 0, so the average
is the accuracy (a boolean score can only be counted in a dashboard, and a 0/1 average shows as 0.9). A failed case, or one that `AssentGuard`
corrected, carries a comment with expected against obtained, category, split and the golden `rationale`. The trace
name is `router.eval/<category>` (the only clean per-category breakdown a Langfuse dashboard offers, because tags
group as a whole set), the tags are `security`/`functional` and `heldout`/`original`, and `langfuse.version` holds
the model. `ROUTER_EVAL_REPLAY=true` publishes the decisions already cached as a run, tagged `replay`, without
calling the model: it spends no quota and skips the cases that have no cached decision.

**RAG eval as an experiment.** `RagEvalTest` does the same in the project `autoops`, with the shared `LangfuseExperiment` of
`platform-commons`: one dataset per set of questions (`autoops-rag-hard`, `autoops-rag-blind`...), one `rag.eval/<category>` trace
per question with the whole search inside, and the scores `rag_retrieval`, `rag_evidence` and `rag_complete` for questions with an
answer or `rag_abstention` for the rest. The run name holds the version, the model, the release and a hash of the prompts, so a run resumed the
next day keeps filling the same experiment; the questions already uploaded are listed in `scripts/eval/out/rag/langfuse-*.json`
and stay out. If Langfuse fails, both evaluations go on without uploading: their model calls spend a daily quota.

**Measured cost.** `scripts/eval/measured_cost.py --since <date>` adds up the generations of those experiments per run, model and
role. Gemini reports the thinking tokens only in `total`, although it bills them as output, so `LangfuseChatModelListener` sends
them as `output_reasoning`, which Langfuse prices. Traces older than that change show a lower cost in the UI; the script corrects them.
Langfuse has no price for `clef-2`; the script has it.

**Saved results as experiments.** `scripts/eval/langfuse_push.py --send` sends the results already stored in
`scripts/eval/results` without calling any model: one dataset per component (`eval-router`, `eval-safety`, `eval-rag-hard`...),
one experiment per measured configuration and one `eval.<component>/<category>` trace per case, in the project of its
application and in the `sdk-experiment` environment. Scores: `eval_correct` (100 or 0), `eval_failure` (categorical: the kind
of failure, or `ninguno`) and, for the RAG, one `rag_*` score per stage (`rag_found`, `rag_kept`, `rag_facts`, `rag_grounded`...). The span
starts at noon UTC of the day of the measurement, so set the date range accordingly. Ids derive from the run and the case, and
Langfuse overwrites a repeated score but stores a repeated span twice, so the script reads the stored spans first and skips
them.

The dashboard `Router eval` (Dashboards, project `l1-copilot`) is built in the Langfuse UI, not from the repository,
so it is lost if Langfuse's database is. Langfuse has no gauge: the widgets are numbers, bars, a pivot table and a time
series, and a 100-or-0 average reads directly as a percentage. It has a row of six numbers (accuracy, accuracy with
`AssentGuard`, security, functional, held-out and cases evaluated), accuracy by category, a pivot of raw against guarded
by category, failed cases by category, accuracy by model and by case type, accuracy by model over time, and, from the
model calls themselves, latency p95, cost and failed calls per model. At the top, `Filters` takes `Version` (the model,
typed), `Trace Name` (`router.eval/<category>`), `Tags` (`security`, `functional`, `heldout`, `original`) and `Score
Name`; set the date range to more than one day, because the default shows only today.

To rebuild it, create the widgets as custom charts on the view `Scores Numeric` (metric `Value` / `Avg`; count for the
case counts) with the filters `Score Name` any of `router_accuracy` (`router_guarded_accuracy` for the guarded number)
and `Environment` any of `sdk-experiment`, with the breakdown `Trace Name` (category), `Trace Version` (model) or `Tags`
(case type); the three model-call widgets use the view `Observations` with the breakdown `Provided Model Name`. The
same can be done faster through the UI's own tRPC endpoints `dashboardWidgets.create` and
`dashboard.updateDashboardDefinition` (internal API, it may change between Langfuse versions).

The test forces the `sdk-experiment` environment (the one the official SDK uses): Langfuse's default Tracing view
hides it, so the eval cases are read under Experiments, Datasets and Scores and stay out of the app's own traces.

## 8. Verification without `@SpringBootTest`

Tests are plain unit tests with an in-memory exporter (`SimpleSpanProcessor` + `InMemorySpanExporter`)
and no network: attribute names, observation types, `node -> generation` nesting, error paths, and the
exact JSON of the score batch (including the per-score `id`). For a transport smoke test, port-forward
`svc/langfuse-web` and `POST` a minimal JSON span to `/api/public/otel/v1/traces` with the Basic header:
a 4xx means a wrong key pair or path; a 2xx with nothing in the UI points to the ingestion-version header.
In short-lived runs call `forceFlush()` before exiting: the batch processor drops pending spans otherwise.

## 9. Risks

1. Prompts carry document fragments (AutoOps) or user messages and order data (L1): with
   `capture-content: true` they leave the pod. The switch exists; leaving it on is a conscious choice.
2. A slow or down endpoint can fill the batch queue and drop spans silently (10 s timeout, best-effort).
3. Not verified: whether Spring AI exposes an MCP session id for `langfuse.session.id`, and whether
   `GoogleAiEmbeddingModel` accepts listeners (query embeddings are not traced).
