# AutoOps MCP

An **MCP (Model Context Protocol) server** that gives an AI assistant (Claude Code, GitHub Copilot or any MCP
client) **read-only access to a Kubernetes cluster** and an **advanced RAG over internal documentation**, so
it can debug running applications with real data instead of guessing.

AutoOps is not a chatbot: the MCP client does the reasoning. The server only exposes tools and data, safely.

## The problem

When an application fails in the cluster, a developer jumps between `kubectl describe`, events, logs, Grafana
and the internal wiki to work out what happened. AutoOps puts all of that within reach of the assistant they
already use: the assistant asks for a pod diagnosis, aggregated logs around a timestamp or the internal
standard that applies, and reasons about the cause with facts from the cluster.

## Architecture

```mermaid
flowchart LR
    client[MCP client<br/>Claude Code / Copilot] -- Streamable HTTP /mcp --> mcp
    ui[Search chat<br/>Angular] -- POST /search --> search

    subgraph app[autoops backend - Spring Boot]
        mcp[Spring AI MCP Server<br/>@Tool beans]
        search[SearchController<br/>+ AnswerComposer]
        k8s[K8sInspectionService]
        lokigw[LokiGateway]
        rag[RagService]
        crag[CRAG graph<br/>LangGraph4j]
        ingest[IngestionService<br/>/admin/*, token protected]
    end

    mcp --> k8s & lokigw & rag
    search --> rag
    rag --> crag
    crag --> weaviate[(Weaviate<br/>hybrid search)]
    crag --> gemini[[Gemini<br/>split / translate / grade / rewrite]]
    k8s -- read-only ServiceAccount --> api[[Kubernetes API]]
    lokigw --> loki[(Loki)]
    ingest --> github[[GitHub API]] & wikijs[Wiki.js GraphQL]
    ingest --> weaviate
```

### Corrective RAG (CRAG) loop

`search_docs` and `/search` share one retrieval core: a LangGraph4j subgraph that keeps searching until a
grader confirms that the chunks answer the question, or the iteration cap is reached. A question that asks for several things runs it once per part.

```mermaid
flowchart LR
    start((start)) --> split[split<br/>one loop per part] --> first[retrieve<br/>hybrid search]
    first --> topK[topK<br/>best k] --> grade{grade<br/>do the chunks<br/>answer?}
    grade -- covered or cap reached --> expand[expand<br/>section auto-merging] --> done((end))
    grade -- retry --> rewrite[rewrite<br/>query + wider k] --> first
```

- **Hybrid search** in Weaviate (vector + BM25), and a reranker that decides the order of what the search finds: **`gemini-decision-2`**,
  one call per ordering, with **a self-hosted cross-encoder** ([Horizon small](https://huggingface.co/Horizon-Labs/multilingual-reranker-small),
  CPU only) behind it; if that fails too, the search order stands. Gemini was chosen on the same questions used to compare, so its gain
  still has to be confirmed on new ones ([numbers](docs/adr.md#adr-015-gemini-decision-2-reranks-the-self-hosted-model-is-the-backup)).
- **A question that asks for several things is split before searching.** One vector for two things lets one hide the other, so each part (three at most) has its own
  search, order, grading and retries, and the writer gets the findings of all of them. `gemini-decision-1` finds those
  questions and a chat model writes the parts; if either is unavailable the question is searched whole ([numbers](docs/adr.md#adr-020-a-decision-model-grades-and-a-question-that-asks-for-several-things-is-split-before-searching)).
- **The first search is made in Spanish and in English**: the question and its translation ([numbers](docs/adr.md#adr-019-the-first-search-also-looks-for-the-question-in-the-other-language-and-eight-chunks-are-read)).
- **One rewrite per retry**, searched in Spanish and in English ([numbers](docs/adr.md#adr-017-the-retry-rewrite-names-the-concept-and-searches-in-spanish-and-english)), with a wider `k` and more candidates (10, then 20, then 25), merged with what earlier passes found. Chunks already scored are not scored again.
- **A decision model grades** ([ADR-020](docs/adr.md#adr-020-a-decision-model-grades-and-a-question-that-asks-for-several-things-is-split-before-searching)): `gemini-decision-1` says how likely it is that the chunks answer the question as
  it was asked. The best reranker score weighs 30 % in whether to search again, but it never decides alone: a high score is not a reliable proxy for relevance, and a low one neither
  refuses nor cautions an answer. If the model fails or has no quota, the chat model grades as before.
- **Section auto-merging** after grading: a section of up to 8,000 characters is returned whole;
  a larger one, each hit with its neighbours, bounded to the section.
- **Four confidence levels** (`high | medium | low | none`). With `none` the chat says the docs do not cover it, in
  code and without calling the model.
- **An unbacked answer is never shown as confident**: if the written answer keeps no valid citation, its confidence
  drops to `low`; if the writer itself marks that no fragment answers (`[0]`), it is `none` and no source is listed.
- **A last judge checks the answer**: `gemini-decision-1` reads the question, the written answer and the passages the writer had, and `gemini-decision-2` settles only what the first one doubts. If
  something in the answer does not come from them, or it may not answer what was asked, the confidence drops to `low` and the chat says which. A question split into parts is checked part by part, in the same call, and the worst part counts. It never changes or blocks the answer, and if both fail nothing
  changes ([ADR-018](docs/adr.md#adr-018-the-writer-always-answers-and-a-judge-only-lowers-the-confidence)).
- **Citations written by code**: the model cites a fragment number and code turns it into a footnote linked to the
  document, with the sources listed under the same numbers, so a source cannot be made up. Every fragment carries its path, so a figure of one project is not given as the answer for another.
- **Always answers in Spanish**, the language of the documents.

## MCP tools

| Tool | Purpose |
|---|---|
| `search_docs` | Corrective RAG over the internal documentation; returns chunks, source, section, score and confidence. |
| `diagnose_pod` | One-call dossier of a pod: phase, conditions, not-ready reason, restarts, recent events and log tail. |
| `list_pods` / `list_workloads` | Status of pods and Deployments/StatefulSets/DaemonSets. |
| `describe_pod` / `list_events` / `pod_logs` | Building blocks for the client's own analysis. |
| `query_logs` | Aggregated history across the pods of a namespace from Loki, narrowed by time window or timestamp. |
| `ping` | Connectivity check. |

Cluster access is **strictly read-only**: the ServiceAccount in [`infra/rbac-autoops.yaml`](../infra/rbac-autoops.yaml)
cannot write anything and cannot read Secrets. On top of that, in code: an allowlist of namespaces for every tool
(`autoops.tools.allowed-namespaces`), credentials redacted from logs and events, and that text returned as untrusted
data. What this does and does not solve is in the [threat model](docs/threat-model.md).

### A real session

![Claude Code with Opus asks why payments-api keeps failing, calls six AutoOps tools including diagnose_pod, finds the missing PAYMENTS_DB_URL variable in the log and gives the commands to fix it](../docs/img/autoops-diagnose-session.gif)

A rendered transcript of a real Claude Code session, not a screen capture: the question, the tool calls and the
answer are as recorded, the `diagnose_pod` result is trimmed to the fields that matter and the other
results are collapsed
([`render-transcript.py`](../scripts/readme-media/render-transcript.py)). The failing app is a stub that exits
because a variable is missing ([`demo-broken.yaml`](../scripts/readme-media/demo-broken.yaml)). The session had
the cluster and log tools only; `search_docs` was left out.

And the read-only guarantee, checked against the cluster (the last two must answer `no`):

```console
$ kubectl auth can-i list pods    --as=system:serviceaccount:autoops:autoops-mcp -A
yes
$ kubectl auth can-i get pods/log --as=system:serviceaccount:autoops:autoops-mcp -A
yes
$ kubectl auth can-i get secrets  --as=system:serviceaccount:autoops:autoops-mcp -A
no
$ kubectl auth can-i delete pods  --as=system:serviceaccount:autoops:autoops-mcp -A
no
```

## Stack

Java 17 · Spring Boot 4.1 · **Spring AI 2.0 MCP Server** (Streamable HTTP) · **LangChain4j 1.23** (Gemini chat
and embeddings) · **LangGraph4j 1.8** (CRAG subgraph) · Weaviate 1.27 · Horizon small reranker on ONNX Runtime · fabric8 Kubernetes
client · Loki · Angular 22 · Helm on k3s (Rancher Desktop).

## Running it

**Tests** (no cluster or API key needed; the LLM and the external APIs are replaced by test doubles):

```bash
cd autoops/backend
./mvnw -f ../../platform-commons/pom.xml install   # shared library, once and after changing it
./mvnw verify
```

**Backend on the host**, against the cluster services through port-forwards:

```bash
kubectl port-forward svc/weaviate 8088:8080 -n infra &
kubectl port-forward svc/loki 3100:3100 -n observability &
export GEMINI_API_KEY=...          # free key at https://aistudio.google.com/app/apikey
export AUTOOPS_ADMIN_TOKEN=...     # any long random string, protects /admin/*
cd autoops/backend && ./mvnw spring-boot:run
```

The JVM must run with `-Dfile.encoding=UTF-8` (the prompt files are read with the default charset): the
pom, `.mvn/jvm.config`, the IDE run configurations and the Helm values already set it, and the backend
refuses to start otherwise. Set it yourself if you launch the jar or the main class by hand.

The Kubernetes tools use the current kubeconfig context. The search chat runs with
`cd autoops/frontend && npm ci && npm start` (http://localhost:4199).

**On k3s**, after the shared platform is in place (see [`infra/INFRA.md`](../infra/INFRA.md)):

```bash
./infra/scripts/deploy.sh --project autoops --component all
./infra/scripts/setup-app-ingress.sh --project autoops
bash infra/scripts/ingest-autoops.sh --reset      # indexes this repository's docs into Weaviate
```

`AUTOOPS_MCP_TOKEN` is a required deploy variable (`openssl rand -hex 32` into `infra/.env.local`): the deploy
aborts without it. Then point an MCP client at `http://autoops.local/mcp` sending the same value in the
`X-MCP-Token` header; for Claude Code the repo already ships [`.mcp.json`](../.mcp.json), which reads it from the
environment variable `AUTOOPS_MCP_TOKEN` (on Windows a user environment variable; restart the client after setting it).

## Evaluation

> **Pending re-measurement.** These end-to-end RAG figures were measured with the design of 26 December or earlier. The prompts,
> the reranker, the embedding format and the retries have changed since, so they do not measure the current pipeline.

**70 of 77 blind questions end right**, from the search to the citation: 43 of 47 in the first set and 27 of 30 in the second. When the documents do
not cover the question it says so in 22 of 24 (7 of 8 and 15 of 16; 11 of 11 in the hard set). The self-hosted reranker is a clear improvement: the right section comes first in 134 of 238
questions instead of 99, and where it decides whether the model sees that section, right answers go from 18 to 24 of 24.

The results, stage by stage, are in [`docs/evaluation.md`](../docs/evaluation.md#the-rag-stage-by-stage) and the
[report](https://mikel0ne.github.io/ai-platform-portfolio/). Sets of questions over the real documentation:

| Set | Questions | What it is for |
|---|---|---|
| [`rag-golden-set.json`](backend/src/test/resources/rag-golden-set.json) | 44 | Baseline, robustness (typos, languages, multi-hop), unanswerable and security questions |
| [`rag-golden-hard.json`](backend/src/test/resources/rag-golden-hard.json) | 44 | Exact values, look-alike projects, answers split across documents, false premises, things almost documented |
| [`rag-golden-blind.json`](backend/src/test/resources/rag-golden-blind.json) | 47 | Written after the design was closed, and run once |
| [`rag-golden-blind-v2.json`](backend/src/test/resources/rag-golden-blind-v2.json) | 30 | A second blind set, mostly questions the documents do not answer. Run once |

`RagGoldenSetTest` checks on every build that each expected section exists and holds the expected facts.
Against real models, all opt-in:

- `RagRetrievalEvalTest` compares search designs: hit@1, hit@5, MRR and whether every needed section arrives;
- `RagEvalTest` runs the whole pipeline and saves each answer with its evidence, confidence and calls;
- [`rag_judge_eval.py`](../scripts/eval/rag_judge_eval.py) checks that every claim is backed by the documents. Figures
  are checked by code, which covers what the judge misses (half of the altered ones). Next: human labels to check the judge itself.

**Estimated cost** on the paid Gemini tier (free tier today): about $0.002 per search with Gemini 3.5
Flash-Lite, retries included ($0.005 the dearest of 91 measured questions), and roughly 25% less with 3.1: about $2 per 1000 searches.
Details in [`docs/evaluation.md`](../docs/evaluation.md#cost).

How to run them, with their own Weaviate collections: [`scripts/eval/README.md`](../scripts/eval/README.md) (Spanish).

## Design decisions

The full text is in [`docs/adr.md`](docs/adr.md):

| ADR | Decision |
|---|---|
| 001 | The product is an MCP server, not a copilot: the client reasons, the server provides data. |
| 002 | One application with two fronts (MCP tool and search chat) over a shared RAG core. |
| 003 | LLM and embedding provider behind an abstraction; Gemini free tier by default. |
| 004 | Spring AI for the MCP protocol, LangChain4j for the RAG. |
| 005 | Weaviate instead of pgvector, through the raw client to get hybrid search. |
| 006 | Read-only access to the cluster, enforced by RBAC. |
| 007 | Corrective RAG as a LangGraph4j subgraph with the iteration cap on the edge. |
| 008 | Streamable HTTP transport inside the cluster. |
| 009 | Aggregated logs through Loki to complement the live pod log. |
| 010-011 | Multi-source ingestion (GitHub, Wiki.js) with hybrid chunking, and query-time section auto-merging instead of a stored neighbour window. |
| 012 | Search weighs vectors more, and code writes the citations. |
| 013 | A self-hosted reranker decides the order, with Gemini as its backup (order superseded by 015). |
| 014 | The missing parts of a compound question are searched one by one. |
| 015 | `gemini-decision-2` reranks, the self-hosted model is the backup. |
| 016 | Wider retries, a retry on a low score, and the documented `gemini-embedding-2` format. |
| 017 | The retry rewrite names the concept and searches in Spanish and English. |
| 018 | The writer always gives its best answer, and a judge only lowers the confidence. |

## Security notes

- `/admin/*` (ingestion, vector store drop) requires the `X-Admin-Token` header and is not routed by the Ingress.
- Actuator exposes only `health` and `info`.
- `/mcp` requires the `X-MCP-Token` header and stays closed (401) while `AUTOOPS_MCP_TOKEN` is not set. `/search` has no authentication: this is a local
  demo. A real deployment would put OAuth (the MCP authorization spec) or an authenticating gateway in front of both.
- `/search` is capped by `SearchRateLimiter`, a global in-memory counter (not per client): it only holds with a
  single replica, and a scaled-out deployment would need a shared store or a gateway-level limit.

## Notes

- Internal design docs and infrastructure guides are in Spanish: [`docs/`](docs).
- The sample corpus (`corpus/`) and the wiki pages (`../wiki/content`) are **synthetic demo data**; the RAG also
  indexes this repository's own documentation.
