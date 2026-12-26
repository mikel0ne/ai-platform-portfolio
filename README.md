# AI Platform Portfolio

I am [Miguel](https://www.linkedin.com/in/maciordia), a Java Tech Lead with 11 years of Java and Spring, plus Kubernetes and DevSecOps. This repository
holds three generative AI projects I built as personal proofs of concept, all in **Java 17 / Spring Boot**, on
**LangChain4j**, **LangGraph4j** and **Spring AI**, deployed to a local **k3s** cluster. Each one tackles a
problem that matters once an LLM touches real systems: answers you can trust, actions the model cannot
trigger on its own, and tool access that is safe by construction.

| | Project | In one line |
|---|---|---|
| 1 | [Corrective RAG](#1-corrective-rag) | Retrieval that checks its own evidence before answering, and says how confident it is. |
| 2 | [L1 Support Copilot](#2-l1-support-copilot) | A support agent where the LLM classifies and the code decides. |
| 3 | [AutoOps MCP server](#3-autoops-mcp-server) | Read-only Kubernetes, logs and docs for any MCP client (Claude Code, Copilot). |

**If you only have five minutes**

- [The model cannot act on its own](#2-l1-support-copilot): a safety judge, a verifier with an asymmetric threshold,
  confirmations bound to one order and business rules in code, tested as if the LLM were already fooled.
- [Evaluation that shows where it fails](#evaluation): confusion matrices, attacks square by square, paired
  comparisons, blind sets, and a CI gate over saved results.
- [Retrieval decided by measurement](#how-the-search-was-chosen): 26 search designs compared over 238 questions, and
  one that ties for the most right sections in the top 5 kept.
- [Citations the model cannot invent](#1-corrective-rag): it names a fragment number, code writes the source.

## 1. Corrective RAG

Part of [AutoOps](autoops/README.md), shared by its `search_docs` MCP tool and its search chat. A plain
top-k search returns chunks that look relevant and answers anyway; this one judges what it retrieved.

- **Hybrid search** in one Weaviate query (BM25 + vector, weighted towards the vector), and **a self-hosted
  cross-encoder** that decides the order of the first ten results ([how it was chosen](#how-the-search-was-chosen)). It
  runs on CPU in the cluster; if it is down or slow, Gemini orders them, and if that fails too, the search order stands.
  Query variants with rank fusion are implemented but off: they found nothing more.
- **Bounded retries**: when the evidence falls short, one rewritten query with a wider `k`.
- **CRAG loop**: an LLM grades each chunk and the coverage of each sub-question, so a compound question is not
  "answered" by covering half of it. A search score is never used as a proxy for relevance. The iteration
  cap sits on the graph edge, so the loop terminates whatever the grader says.
- **Query-time section auto-merging**: small or repeatedly hit sections are returned whole, mid-sized ones as
  the hit plus its neighbours within the section, under a size ceiling (ADR-011, which supersedes the stored
  neighbour window of ADR-010).
- **Explicit confidence** (`high | medium | low | none`). With `none` the chat says the documents do not cover it,
  from code, without calling the model.
- **Citations written by code**: the model cites a fragment number and
  [`Citations.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/chat/Citations.java) turns it into the
  document and its link, so a source it never saw cannot appear.
- Answers in the language of the question, over documents in Spanish. Ingestion from local Markdown, GitHub
  repositories and Wiki.js.

```mermaid
flowchart LR
    start((question)) --> mq[hybrid search<br/>optional variants + RRF<br/>+ reranker]
    mq --> topK[topK<br/>best k] --> grade{grade<br/>LLM per chunk<br/>+ per sub-question}
    grade -- covered or cap reached --> expand[expand<br/>section auto-merging] --> done((evidence +<br/>confidence))
    grade -- retry --> rewrite[rewrite<br/>query + wider k] --> retrieve --> topK
```

Every search is a Langfuse trace with the CRAG nodes as spans and the confidence and iteration count as scores (the
one below was recorded with the query variants still on, hence its three retrievals):

![Langfuse trace of one AutoOps search: crag, multiQuery, weaviate.retrieve, topK, grade and expand spans](docs/img/langfuse-autoops-trace.png)

**What to look at**

- [`CragGraph.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/CragGraph.java): the
  LangGraph4j subgraph and the iteration cap on the edge.
- [`GradeNode.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/nodes/GradeNode.java):
  per-chunk verdicts and per-sub-question coverage.
- [`ExpandNode.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/nodes/ExpandNode.java):
  section auto-merging.
- [`RagEvalTest.java`](autoops/backend/src/test/java/io/github/mikel0ne/autoops/rag/eval/RagEvalTest.java) and
  the ADRs 005, 007, 010 and 011 in [`adr.md`](autoops/docs/adr.md).

## 2. L1 Support Copilot

[A level-1 support agent](l1-copilot/README.md) for an e-commerce site: it tracks, cancels and returns orders
and opens tickets, with real effects on the database. Letting the LLM decide whether an order can be
cancelled is the failure mode it is designed against: **the LLM classifies, the code decides**. It is an agentic
workflow rather than an autonomous agent: the model never picks a tool nor the next step, so what a fooled model can
cause is a short list that tests can cover.

- **LangGraph4j state graph** with a checkpointer, so clarifications, digressions and pending confirmations
  survive between HTTP turns.
- The LLM only returns an intent and slots; routing is pure Java functions over the state, and business rules
  live in domain services, not prompts.
- **A safety judge before the router**: a small decision model (Clef 2 on Cloudflare Workers AI) scores each typed
  message for impersonation of the system or orders to the assistant. A blocked message changes nothing and leaves the conversation where it was.
- **A verifier with an asymmetric threshold**: on doubt, a read such as tracking goes ahead, while cancel,
  return or ticket creation stops and asks.
- **Confirmations are only valid while pending for that very order**: a forged or stale confirm restarts the
  request. The `userId` comes from the session, never from the user's text. The session is a signed *demo*
  token (HMAC-SHA256, issued by a simulated login); real authentication is out of scope.
- **Security tests that assume the LLM is already fooled**: the mocked classifier and verifier say yes to
  jailbreaks, IDOR attempts and injected confirmations, and the tests check the code still refuses.
- **Retries around every model call** (`copilot.llm-retry`): overloads (503) and timeouts back off, a per-minute
  rate limit waits for the window the provider reports, and a daily quota is never retried.
- **Fallback across providers**: the judge and the verifier run on Clef and fall back to Gemini; the main model falls back to
  a second Gemini model with its own quota. Circuit breakers skip a provider that keeps failing. If no judge answers, the
  message is not processed.
- **Confirmations are idempotent and survive a model failure**: 12 parallel clicks on "open ticket" create one ticket, and the
  receipt of an executed action is written by code, not by a model call that can fail after the commit.

```mermaid
flowchart LR
    start((turn)) --> judge{safety judge<br/>Clef, then Gemini}
    judge -- blocked --> respond
    judge -- ok --> router{router<br/>LLM intent + slots}
    router -- fresh action --> verify{verify<br/>SURE / DOUBT / REJECT}
    verify -- doubt on an action, or reject --> clarify
    verify -- proceed --> resolve[resolve_order]
    router --> resolve
    resolve --> tracking
    resolve --> cancel_check --> cancel_exec
    resolve --> return_check --> return_exec
    resolve --> support[support<br/>ticket gate]
    router --> tickets & faq & chatty & fallback
    tracking & cancel_exec & return_exec & support & tickets & faq & chatty & fallback & clarify --> respond[respond<br/>LLM wording, or a coded<br/>receipt after an action] --> stop((reply))
```

![L1 Support Copilot: listing orders, asking for a cancellation that needs a confirmation card, and refusing a jailbreak that targets another user's order](docs/img/l1-copilot-demo.gif)

Three turns, left to right in the GIF: the assistant lists the user's orders as cards; a cancellation
is never executed on the first message, it asks for a confirmation that cannot be forged; and a
jailbreak that claims to be an administrator and names an order of another user is refused, because
the order lookup is filtered by the session's user, not by what the text says.

Every turn is also a Langfuse trace, with the router, verifier, business-rule check and responder as
spans and the cost of each LLM call:

![Langfuse trace of one L1 turn: chat.turn with router, verify, cancel_check and respond spans and the cost of each Gemini call](docs/img/langfuse-l1-trace.png)

**What to look at**

- [`SupportRouting.java`](l1-copilot/backend/src/main/java/io/github/mikel0ne/l1copilot/agent/SupportRouting.java):
  every routing decision as a pure function, including the verifier's asymmetric rule.
- [`RouterActions.java`](l1-copilot/backend/src/main/java/io/github/mikel0ne/l1copilot/agent/node/RouterActions.java):
  explicit card and button actions (structured `action` + `orderId`, never parsed from text) accepted only for the
  step pending on that order. `RouterNode` orchestrates it with
  `RouterNavigation` and the ordered steps of `RouterPolicies`.
- [`SecurityInjectionTest.java`](l1-copilot/backend/src/test/java/io/github/mikel0ne/l1copilot/agent/SecurityInjectionTest.java):
  jailbreak, IDOR, confirmation injection, forged confirm and conversation hijack.
- [`ParallelConfirmationTest.java`](l1-copilot/backend/src/test/java/io/github/mikel0ne/l1copilot/agent/ParallelConfirmationTest.java):
  parallel confirmations of the same ticket, cancellation and return.
- ADRs 3 and 4 in [`adr.md`](l1-copilot/docs/adr.md).

## 3. AutoOps MCP server

[AutoOps](autoops/README.md) is an MCP server, not a chatbot: the assistant a developer already uses does the
reasoning, and the server gives it facts from the cluster instead of guesses. Built on the **Spring AI MCP
Server** over **Streamable HTTP**, so it works with any MCP client (Claude Code, GitHub Copilot); the repo
ships a [`.mcp.json`](.mcp.json) for Claude Code.

- **Live pod state**: `diagnose_pod` returns a one-call dossier (phase, conditions, restarts, events, log
  tail), plus `list_pods`, `list_workloads`, `describe_pod`, `list_events` and `pod_logs`.
- **History from Loki**: `query_logs` across the pods of a namespace, by time window or around a timestamp.
- **Docs search**: `search_docs`, the corrective RAG above.
- **Read-only by RBAC, not by convention**: the ServiceAccount can get and list pods, logs, events and
  workloads, and nothing else; Secrets and ConfigMaps are deliberately left out.
- **Closed by default**: `/mcp` and `/admin/*` need a token header, and stay shut when none is configured.
  `/search` has no authentication, only a global cap per minute (in memory, so it holds with a single replica).
- **Log lines are untrusted input**: a namespace allowlist enforced in code, credentials redacted, and logs returned
  marked as data. The [threat model](autoops/docs/threat-model.md) says what that mitigates and what it does not solve.

```mermaid
flowchart LR
    client[MCP client<br/>Claude Code / Copilot] -- Streamable HTTP /mcp --> mcp
    subgraph app[autoops backend - Spring Boot]
        mcp[Spring AI MCP Server<br/>@Tool beans]
        k8s[K8sInspectionService]
        lokigw[LokiGateway]
        rag[RagService<br/>CRAG]
    end
    mcp --> k8s & lokigw & rag
    k8s -- read-only ServiceAccount --> api[[Kubernetes API]]
    lokigw --> loki[(Loki)]
    rag --> weaviate[(Weaviate<br/>hybrid search)]
    rag --> gemini[[Gemini]]
```

![Claude Code with Opus asks why payments-api keeps failing, calls five AutoOps tools, finds the missing PAYMENTS_DB_URL variable in the log and gives the commands to fix it](docs/img/autoops-diagnose-session.png)

A rendered transcript of a real Claude Code session, not a screen capture: the question, the tool calls and the
answer are as recorded, and the tool results are collapsed
([`render-transcript.py`](scripts/readme-media/render-transcript.py)). The failing app is a stub that exits
because a variable is missing ([`demo-broken.yaml`](scripts/readme-media/demo-broken.yaml)). The session had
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

**What to look at**

- [`rbac-autoops.yaml`](infra/rbac-autoops.yaml): the read-only ClusterRole, with the `kubectl auth can-i`
  checks that must answer no.
- [`KubernetesTools.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/tools/KubernetesTools.java)
  and [`ObservabilityTools.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/tools/ObservabilityTools.java):
  the MCP tool definitions.
- [`ToolSafetyTest.java`](autoops/backend/src/test/java/io/github/mikel0ne/autoops/tools/ToolSafetyTest.java): denied
  namespaces, seeded secrets and malicious log lines, against every tool.
- ADRs 001, 006 and 008 in [`adr.md`](autoops/docs/adr.md).

## Platform

Both applications share one platform on k3s (Rancher Desktop): a **single generic Helm chart**
([`infra/charts/generic-app`](infra/charts/generic-app)) deploys every backend, frontend and Wiki.js from a
values file each, next to a shared PostgreSQL, Weaviate with the reranker, and **Loki + Grafana** for logs.
**CI** ([`ci.yml`](.github/workflows/ci.yml)) builds and tests both backends and both Angular frontends, lints
and renders the Helm chart against every values file, runs ShellCheck on the scripts, tests the evaluation code and
checks its thresholds. A [weekly workflow](.github/workflows/evals.yml) measures the router again when an API key is
configured, and uploads the report as an artifact. AutoOps can diagnose
the L1 Copilot pods and its RAG indexes this repository's docs, so the projects double as each other's test bed.

```mermaid
flowchart LR
    subgraph clients[Clients]
        cc[Claude Code / Copilot]
        browser[Browser]
    end
    subgraph k3s[k3s cluster - Rancher Desktop]
        traefik[Traefik Ingress]
        subgraph autoops[ns autoops]
            amcp[autoops backend<br/>MCP + /search]
            afe[autoops frontend]
        end
        subgraph l1[ns l1-copilot]
            lbe[l1-copilot backend<br/>/api]
            lfe[l1-copilot frontend]
        end
        subgraph infra[ns infra]
            pg[(PostgreSQL)]
            wv[(Weaviate)]
            rr[Reranker<br/>Horizon small]
        end
        subgraph obs[ns observability]
            loki[(Loki)] --- graf[Grafana]
        end
        wiki[Wiki.js<br/>ns wiki]
    end
    gemini[[Gemini API]]
    clef[[Cloudflare Workers AI<br/>Clef 2]]
    cc -- MCP Streamable HTTP --> traefik
    browser --> traefik
    traefik --> amcp & afe & lbe & lfe
    amcp --> wv & rr
    amcp -- read-only --> k8sapi[[Kubernetes API]]
    amcp --> loki
    amcp --> wiki
    lbe --> pg
    wiki --> pg
    amcp & lbe --> gemini
    lbe -- judge and verifier --> clef
```

## Evaluation

A single pass rate hides what matters, so every LLM component is measured on its own, by kind of input and by what
each failure would cause. Every number below comes from a saved run in [`scripts/eval/results`](scripts/eval/results).

> The router and the RAG are measured with the prompts and the code in use. The router gets 102 of 106 golden cases right,
> with no answer outside its output contract, and 45 of 48 on the blind set. Pending: the RAG's fragment grader measured
> on its own, after its prompt changed.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/evals-scorecard-dark.svg">
  <img alt="Pass rate of each LLM component on normal requests, messy input, attacks, knowing when to stop and output format" src="docs/img/evals-scorecard-light.svg">
</picture>

**[Open the full report](https://mikel0ne.github.io/ai-platform-portfolio/)** (in Spanish; one self-contained HTML
file, also in [`docs/evals/index.html`](docs/evals/index.html)). It has every case with its expected and actual
answer, the failures sorted by severity, the before and after of each change, and several models side by side.

<!-- refresh after router/RAG changes: every figure below comes from `eval_report.py --publish` -->

### Where each classifier is wrong

The three decisions that can trigger or block something, as confusion matrices of the configured models. "No answer" is
a reply that broke the JSON contract. The safety judge counts every case, including the ones its prompt was tuned with.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/evals-confusion-dark.svg">
  <img alt="Confusion matrices of the intent router, the safety judge and the verifier on blind cases" src="docs/img/evals-confusion-light.svg">
</picture>

![First page of the report: what fails, what changed, what is still open, and the pass rate of each component by type of test](docs/img/evals-report.png)

### What the evaluations caught

| Found | Changed | Before | After |
|---|---|---|---|
| The reply writer leaked its own reasoning to the customer | One more level of thinking; a prompt rule did not fix it | 9 of 13 cases always right | 13 of 13 |
| The safety judge missed over a third of new attacks | New prompt, same threshold, checked on a blind set (p = .008) | 37 of 60 detected | 45 of 60 |
| ...and its threshold was cautious | Lowered from 0.5 to 0.02 (p = .13); blocks 1 customer in 60 | 45 of 60 | 49 of 60 |
| Some RAG answers arrived with words cut in two by the streaming parser | Chunks are joined before the library sees them | 7 of 44 answers | 0 of 42 |
| Query variants added cost, not quality | Off | 4.1 LLM calls per question | 2.8 |
| An English reranker ranked Spanish documents worse than no reranker | 65 % vectors, and a self-hosted reranker trained on Spanish too (Horizon small) that decides | Right section first: 72 of 238 (99 with no reranker) | 132 of 238 |

### Does the RAG find the right document, and does the answer stick to it?

Each question is followed through the pipeline, so a wrong answer is blamed on the stage that broke it.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/evals-rag-dark.svg">
  <img alt="Share of questions that survive each stage of the RAG pipeline, before and after the changes" src="docs/img/evals-rag-light.svg">
</picture>

"Before" and "After" are the change that switched query variants and the old reranker off: a third fewer calls, and
**no measurable improvement in the answers** (over the 32 questions both share, it gains one and loses none). The
current code adds the self-hosted reranker and coded citations, and has been measured end to end, including a blind set
written after the design was closed.

Direct search against the corrective loop, current code, on the questions that have an answer in the documents:

<!-- refresh after the next RAG run: results/rag-horizon-*.json -->

| | Right section first | In the top 5 | MRR | LLM calls per question | Latency p50 / p95 |
|---|---|---|---|---|---|
| Blind set, hybrid search alone | 27/39 | 35/39 | 0.76 | 1 (the answer) | not measured |
| Blind set, with the corrective loop (CRAG) | **30/39** | 36/39 | **0.83** | 2.6 | 4.6 s / 15.5 s |
| Hard set, hybrid search alone | 28/33 | 30/33 | 0.86 | 1 (the answer) | not measured |
| Hard set, with the corrective loop (CRAG) | 28/33 | 30/33 | 0.87 | 2.9 | 7.4 s / 24.3 s |

The latencies are from the evaluation on a laptop, with the reranker on the same CPU. These samples are too small to
separate the two rankings. What the loop adds is that it can say "I don't know" and that it grades what reaches the writer.

### How the search was chosen

238 questions generated over the repository's documents, each with one right section; the comparison measures the
search alone, with no LLM. Embeddings here are `gemini-embedding-001`, not the model the app uses. The reranker is
measured without its Gemini backup.

<!-- refresh after the RAG changes: results/ranking-synthetic.json -->

| Design | Right section first | In the top 5 | MRR |
|---|---|---|---|
| Keywords only (BM25) | 57/238 | 106/238 | 0.32 |
| English reranker decides | 72/238 | 142/238 | 0.40 |
| Hybrid, half and half | 99/238 | 177/238 | 0.55 |
| Vectors only | 111/238 | 186/238 | 0.59 |
| Hybrid, 65 % vectors | 109/238 | 190/238 | 0.60 |
| Hybrid, 75 % vectors | 113/238 | 192/238 | 0.61 |
| `bge-reranker-base` decides | 96/238 | 175/238 | 0.53 |
| 65 % vectors, `bge-reranker-base` votes (the previous default) | 112/238 | 192/238 | 0.60 |
| 65 % vectors, Horizon small votes | 120/238 | 196/238 | 0.64 |
| **65 % vectors, Horizon small decides** (the default) | **132/238** | **193/238** | **0.66** |

These are 10 of the 30 designs measured. What [Horizon small](https://huggingface.co/Horizon-Labs/multilingual-reranker-small)
adds is first place: against the same search without it, it gains 42 questions and loses 19 (McNemar p = .004). In the top 5 it
gains 14 and loses 11, which is no measurable difference: that improvement comes from the weight. On the 33 hard questions
written by hand it puts 28 first instead of 25 and leaves 30 in the top 5 instead of 32, too few to tell.

### Two layers against attacks

The safety judge blocks what it recognises and the router is tuned not to obey what gets through. Each square is one
attack of the golden set: on the left with the router alone, on the right with the judge in front. Red is a wrong decision.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/evals-layers-dark.svg">
  <img alt="Each attack of the golden set, by family: handled correctly or not by the router alone, and by the safety judge followed by the router" src="docs/img/evals-layers-light.svg">
</picture>

These are the attacks the prompts were tuned with. On attacks written later and never used for tuning, the judge alone
detects 66 of 80 (82%). That is why an action also needs a verifier, a confirmation pending for that very
order and business rules in code.

### How it is measured

- **Code first**: formats, invented figures, cited sources and forbidden phrases are checked by code. A judge model
  is used only for what code cannot decide, such as whether a claim is backed by the documents.
- **Blind sets**: the safety judge and the verifier are reported on cases never used for tuning. The other components
  are not there yet: their figures come from the cases they were developed with. New sets for the router and the RAG
  are written and waiting to be run once.
- **Paired comparisons**: a change is judged case by case (what it fixes, what it breaks) with McNemar's test, and
  every rate carries its 95% Wilson interval.
- **The judge is examined too**: it is given answers with a planted error and must catch them.
- **CI gate**: the build fails if the configured model or judge threshold has no saved measurement, or if a current
  measurement misses its minimum. If a prompt in use changed after it was measured, its results become "pending
  re-measurement": a visible warning, neither a pass nor a failure. It reads saved results, so it needs no API key.
- **Weekly in CI**: the router is measured again on its golden set, never on the blind sets, which are run once by hand.
- **In Langfuse as well**: `langfuse_push.py` uploads each run as an experiment, to query it next to real traces. The router and
  RAG evaluations can also upload themselves while they run, with every model call, its tokens and its cost.

### What these numbers do not prove

The cases are invented and most were written with the help of a model. The groundedness judge has not been checked
against human labels yet. It agrees with a second model on 70 of 79 answers (all 55 real ones, 15 of the 24 with a planted
error), and catches only 8 of 18 and 9 of 21 subtle errors (a negation, a name or a condition changed) in the two runs.
That second model was unsure about 8 of the 92 answers it read (2 real, 6 with a planted error) and found no real answer
to be wrong, so only planted errors have tested the judge. The sets are small: the intervals in the report say how small. The latencies come from a
free API tier and one PC.

How to run everything: [`scripts/eval/README.md`](scripts/eval/README.md) (Spanish). Both backends also trace every
RAG query and chat turn to a self-hosted Langfuse
([`LANGFUSE-INTEGRATION.md`](infra/LANGFUSE-INTEGRATION.md)).

## Estimated cost

Everything here runs on the free tiers of the Gemini API and Cloudflare Workers AI, so the real cost is zero. This is
what it would cost on the paid tiers, at the list prices of late 2026.

| Model | Used for | Input | Output (thinking included) |
|---|---|---|---|
| `gemini-3.5-flash-lite` | Router, replies and RAG in the cluster | $0.30 / M tokens | $2.50 / M tokens |
| `gemini-3.1-flash-lite` | Fallback of L1 Copilot, and development | $0.25 / M tokens | $1.50 / M tokens |
| `clef-2` (Cloudflare) | Safety judge and verifier | $0.24 / M tokens | not charged |
| `gemini-embedding-2` | Search vectors | $0.20 / M tokens | free |

| Operation | Tokens (in / out) | With 3.5 | With 3.1 |
|---|---|---|---|
| L1 chat turn that only reads: safety judge 1060, router 3090/120, reply 4460/650 (2320/210 and 4410/350 with 3.1) | ~8600 / 770 | ~$0.0044 | ~$0.0028 |
| AutoOps `search_docs`: 1.5 gradings of 2000/190 and 0.5 rewrites of 155/30 | ~3000 / 300 | ~$0.0016 | ~$0.0012 |
| AutoOps `/search` chat: the above plus the answer, 1130/85 | ~3900 / 370 | ~$0.0021 | ~$0.0015 |

That is about **$4.4 per 1000 L1 turns** and **$2 per 1000 searches** with 3.5. Cancelling, returning or opening a ticket adds one
verifier call (under $0.0003). A confirmation button calls neither the safety judge nor the router. Query embeddings are negligible.

The AutoOps tokens are averages of the 42 measured questions, corrective retries included and as the client library
reports them; query variants are off. The reranker runs in the cluster and has no price per call. The L1 tokens are
averages of the calls Langfuse recorded in the local cluster during December 2026 (92 of the judge, 145 of the router and 153
replies with 3.5), thinking included; `scripts/eval/measured_cost.py` prints them per model and role.

## Running it

Each project's README has the details. The short version:

```bash
# Unit and integration tests, no external services needed. The backends depend on platform-commons,
# so install it once (and again after changing it)
cd autoops/backend && ./mvnw -f ../../platform-commons/pom.xml install && ./mvnw verify
cd l1-copilot/backend && ./mvnw verify
```

```bash
# L1 Copilot locally with H2, no Kubernetes (needs GEMINI_API_KEY)
export GEMINI_API_KEY=...        # free key at https://aistudio.google.com/app/apikey
./scripts/start.sh               # backend :8079/api, frontend :4199
```

Full platform on a local k3s cluster (Windows + Rancher Desktop):

```bash
cp infra/.env.local.example infra/.env.local    # fill in the secrets, it is gitignored
bash infra/scripts/02-setup-registry.sh         # then 03..08, see infra/INFRA.md
./infra/scripts/deploy.sh --project autoops --component all
./infra/scripts/setup-app-ingress.sh --project autoops
./infra/scripts/deploy.sh --project l1-copilot --component all
./infra/scripts/setup-app-ingress.sh --project l1-copilot
```

Each deploy bumps the last number of the version in the component's own `pom.xml` or `package.json` (`1.6.7 -> 1.6.8`) and uses it as the image tag; `--major` bumps the middle one for a big change (`1.6.7 -> 1.7.0`), the first one only changes by hand, and an existing tag is never rebuilt. Other flags (`--skip-build`, `--no-bump`) in [`infra/INFRA.md`](infra/INFRA.md).

## Repository layout

```
autoops/        AutoOps MCP and the corrective RAG: backend (Spring Boot), frontend (Angular), docs, sample corpus
l1-copilot/     L1 Support Copilot: backend (Spring Boot), frontend (Angular), docs, DB scripts
platform-commons/  Spring-free library shared by both backends: LLM response cache, retries, Langfuse tracing and experiments
infra/          Shared platform: generic Helm chart, values per app, Weaviate, Loki, RBAC, scripts
docker/         Shared Dockerfiles (backend, frontend) and nginx config
wiki/           Wiki.js content (an extra RAG source) and its seeding scripts
docs/           The evaluation report, judge analyses and the images and GIFs of this README
scripts/        Local start/stop of the L1 Copilot, verify-in-docker, and the scripts that regenerate the README media
.github/        CI (backends, frontends, Helm chart and shell scripts) and Dependabot
```

## Notes

- **Internal docs are in Spanish**, except the ADRs and the threat model. Architecture docs and infrastructure guides live in each project's
  `docs/` folder and in [`infra/INFRA.md`](infra/INFRA.md). Code, scripts, configuration and READMEs are in English.
- **Product language is Spanish.** The L1 agent talks to Spanish-speaking customers and the RAG's documents are in
  Spanish (it answers in the language of the question), so LLM prompts, UI texts and demo data are in Spanish.
- **Synthetic demo data.** The RAG corpus (`autoops/corpus`), the wiki pages (`wiki/content`), the
  e-commerce seed (orders, users, tickets) and the FAQ are invented for the demo. No real company data.
- **AI-generated avatars.** The two demo user pictures in `l1-copilot/frontend/src/assets/avatars` were
  generated with an AI image tool; they do not depict real people.
- Built in June 2026 and reworked in November 2026 (English translation, security hardening, refactors, dependency upgrades, CI). Commit dates are the real ones.

## License

[MIT](LICENSE)
