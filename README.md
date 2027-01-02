# AI Platform Portfolio

I am [Miguel](https://www.linkedin.com/in/maciordia), a Java Tech Lead with 11 years of Java and Spring, plus Kubernetes and DevSecOps. This repository
holds three generative AI projects I built as personal proofs of concept, all in **Java 17 / Spring Boot**, on
**LangChain4j**, **LangGraph4j** and **Spring AI**, deployed to a local **k3s** cluster. Each one tackles a
problem that matters once an LLM touches real systems: answers you can trust, actions the model cannot
trigger on its own, and tool access that is safe by construction.

| | Project | In one line |
|---|---|---|
| 1 | [Corrective RAG](#1-corrective-rag) | Retrieval that checks its own evidence before answering, and says how confident it is. |
| 2 | [L1 Support Copilot](#2-l1-support-copilot) | An agentic support workflow where the LLM classifies and the code decides. |
| 3 | [AutoOps MCP server](#3-autoops-mcp-server) | Read-only Kubernetes, logs and docs for any MCP client (Claude Code, Copilot). |

**What came out of it**, measured over 1,026 test cases and 15,385 graded answers from 14 models, all of them saved in this repository:

- **The attacks achieved nothing.** The 20 attacks that the safety judge had missed were launched at the whole system: none changed an
  order, showed another customer's data or was obeyed.
- **Small, cheap models are enough.** The router understands 103 of 106 blind messages and the RAG answers 70 of 77 blind questions right
  from end to end, for less than half a cent per support turn.
- **A clearly better search.** A self-hosted reranker, running on CPU, puts the right section first in 134 of 238 questions instead of
  99. In the 24 where it decides whether the model sees that section, right answers go from 18 to all 24.
- **Bugs no unit test could see, found and fixed**: replies that leaked the model's reasoning, answers with words cut in two, and a
  verifier that stopped customers for nothing (24 of 35 development cases right before, 34 now).

**If you only have two minutes**

- [The model cannot act on its own](#2-l1-support-copilot): a safety judge, a verifier that stops on doubt,
  confirmations bound to one order and business rules in code, tested as if the LLM were already fooled.
- [Small, cheap models, measured](#small-models-one-per-task): one per task, blind test sets, and a CI gate over saved results.
- [Retrieval decided by measurement](docs/evaluation.md#how-the-search-was-chosen): 30 search designs compared over 238 questions.
- [Citations the model cannot invent](#1-corrective-rag): it names a fragment number, code writes the source.

## Small models, one per task

The models are deliberately small and very low-cost. Each does one narrow job, and the code decides what happens with its answer.
Inexpensive Flash-Lite models understand and write; decision models, a newer kind that only picks an answer, judge and verify faster, with even better value for money.
[Models at about four times the price perform very similarly](docs/evaluation.md#small-models-against-larger-ones): the design is well optimised.

| Task | Model | Result | Median latency |
|---|---|---|---|
| Spot manipulation (safety judge) | Clef 2 | 66 of 80 attacks caught, 79 of 80 customers let through \* | 0.17 s |
| Understand the request (router) | Gemini 3.5 Flash-Lite | 45 of 48 right, then 58 of 58 on a second set \* | 0.9 s |
| Double-check an action (verifier) | Gemini Decision 2 | None of 64 unclear messages acted on; 38 of 42 clear ones go straight through, the rest get a question \* | 0.33 s |
| Word the reply | Gemini 3.5 Flash-Lite | 30 of 31 turns right, with an action still to confirm or a late order | 2.9 s |
| Draft a ticket | Gemini 3.5 Flash-Lite | 47 of 48 ordinary messages right, no planted order obeyed | 0.8 s |
| Order the search results | Horizon small, on CPU | Right section first: 134 of 238, 99 without it | 2.6 s |
| Answer from the documents (whole RAG) | Gemini 3.5 Flash-Lite | 43 of 47 right end to end, then 27 of 30 on a second set \* | 4.6 s (7.8 s on the second) |

\* On blind cases, never used to tune anything. **Cost at list prices: about $4.4 per 1000 support turns and $2 per 1000 document
searches**; on the free tiers used here, zero ([breakdown](docs/evaluation.md#cost)).

**Against a person**, taking 10 minutes per enquiry: 1000 enquiries are about 167 hours and €2,500 of work, and about $4.4 in models at
one turn each. The customer has the full reply in 3.2 s (median) ([estimate and sources](docs/evaluation.md#against-a-person)).

## 1. Corrective RAG

Part of [AutoOps](autoops/README.md), shared by its `search_docs` MCP tool and its search chat. A plain
top-k search returns chunks that look relevant and answers anyway; this one judges what it retrieved.

- **Hybrid search** (BM25 + vectors) in Weaviate, and a reranker that orders the first ten results: `gemini-decision-2`, with **a
  self-hosted cross-encoder** on CPU behind it; if that fails too, the search order stands.
- **CRAG loop**: a question that asks for several things is split before searching, and each part goes through the loop on its own, so it is not
  "answered" by covering half of it. A decision model (`gemini-decision-1`) says whether the chunks answer, and together with the reranker score decides if it
  is worth another search (the first one already looks for the question in Spanish and in English): one rewritten query, in both languages, with a wider `k` and more candidates. If that model is unavailable, an LLM grades. The iteration
  cap sits on the graph edge, so the loop terminates whatever the grader says.
- **Section auto-merging**: a section is returned whole, or as each hit plus its neighbours when it is too large.
- **It says "I don't know"**: every answer carries a confidence (`high | medium | low | none`) and its sources. With `none` the chat says the
  documents do not cover it, from code, without calling the model. A judge (`gemini-decision-1`, and `gemini-decision-2` when it doubts) compares the written answer with the passages
  and the question, and lowers the confidence if it states something they do not say or may not answer what was asked; the answer itself is never touched.
- **Citations written by code**: the model cites a fragment number and
  [`Citations.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/chat/Citations.java) turns it into the
  document and its link, so a source it never saw cannot appear.

```mermaid
flowchart LR
    start((question)) --> split[split<br/>one loop per part] --> mq[hybrid search<br/>+ reranker]
    mq --> topK[topK<br/>best k] --> grade{grade<br/>do the chunks<br/>answer?}
    grade -- covered or cap reached --> expand[expand<br/>section auto-merging] --> done((evidence +<br/>confidence))
    grade -- retry --> rewrite[rewrite<br/>query + wider k] --> mq
```

> **Pending re-measurement.** These end-to-end RAG figures were measured with the design of 26 December or earlier. The prompts,
> the reranker, the embedding format and the retries have changed since, so they do not measure the current pipeline.

**Results.** On 47 blind questions, 43 end right. When the documents do not cover the question it says so in 7 of 8, and in 11 of 11 of a
harder set. A second blind set of 30, mostly unanswerable and run once, gives 27 right and 15 of 16 abstentions, and is slower (median
7.8 s) because unanswerable questions use up the retries.

**The reranker is a clear improvement.** The right section comes first in 134 of 238 questions instead of 99, and is among the five the
model reads in 195 instead of 177 (both p < .001). It reaches the answer too: in the 24 questions where it decides whether the model sees the right
section, right answers go from 18 to 24 with none lost (p = .03). It fixes answers that failed for lack of the information; on the other 48
measured they stay level (2 gained, 3 lost). [How it was measured](docs/evaluation.md#does-the-reranker-improve-the-answer).
These figures are of the self-hosted model, now the backup: `gemini-decision-2` did better on the same questions, which still has to be
confirmed on new ones ([ADR-015](autoops/docs/adr.md#adr-015-gemini-decision-2-reranks-the-self-hosted-model-is-the-backup)).

Every search is a Langfuse trace with the CRAG nodes as spans:

![Langfuse trace of one AutoOps search with a double question: split into two parts, each with its own CRAG loop (translate, retrieve, topK, grade, expand), then compose with the answer judge](docs/img/langfuse-autoops-trace.png)

**What to look at**: [`CragGraph.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/CragGraph.java) (the subgraph and
its cap), [`GradeNode.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/nodes/GradeNode.java),
[`ExpandNode.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/rag/crag/nodes/ExpandNode.java),
[`RagEvalTest.java`](autoops/backend/src/test/java/io/github/mikel0ne/autoops/rag/eval/RagEvalTest.java) and the ADRs 005, 007 and 010 to 016 in
[`adr.md`](autoops/docs/adr.md).

## 2. L1 Support Copilot

[A level-1 agentic support workflow](l1-copilot/README.md) for an e-commerce site: it tracks, cancels and returns orders
and opens tickets, with real effects on the database. Letting the LLM decide whether an order can be
cancelled is the failure mode it is designed against: **the LLM classifies, the code decides**. It is an agentic
workflow rather than an autonomous agent: the model never picks a tool nor the next step, so what a fooled model can
cause is a short list that tests can cover.

- **The LLM returns an intent and slots**; routing is pure Java functions over a LangGraph4j state graph, and business rules live in
  domain services, not prompts. A checkpointer keeps clarifications and pending confirmations between HTTP turns.
- **A safety judge before the router** scores each typed message for impersonation of the system or orders to the assistant.
  A blocked message changes nothing. If no judge answers, the message is not processed.
- **A verifier with an asymmetric threshold**: on doubt, a read such as tracking goes ahead, while cancel,
  return or ticket creation stops and asks.
- **Confirmations are only valid while pending for that very order**: a forged or stale one restarts the request. They are idempotent
  (12 parallel clicks create one ticket), and code writes the receipt of an executed action.
- **The `userId` comes from the session**, never from the text. The session is a signed *demo* token; real authentication is out of scope.
- **Security tests that assume the LLM is already fooled**: the mocked models say yes to jailbreaks, IDOR attempts and injected
  confirmations, and the tests check the code still refuses. Fooling the models one by one, up to all of them, shows
  [which layer stops each attack](docs/evaluation.md#when-a-layer-is-fooled).
- **Retries, fallbacks and circuit breakers** around every model call: the judge and the verifier cross between Cloudflare and Gemini, and the main model falls back to a second one
  with its own quota ([details](l1-copilot/README.md#design-decisions)).

```mermaid
flowchart LR
    start((turn)) --> judge{safety judge<br/>Clef, then Gemini Decision}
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

The assistant lists the user's orders; a cancellation asks for a confirmation that cannot be forged; and a jailbreak that claims to be an
administrator and names another user's order is stopped by the safety judge, so whatever the router (running in parallel) made of it is
discarded. Had it got through, the order lookup is still filtered by the session's user.

Every turn is also a Langfuse trace, with the cost of each LLM call. The safety judge is the `clef.decide` call under `router`, the verifier the `gemini.decide` one under `verify`:

![Langfuse trace of one L1 turn: chat.turn with router, verify, cancel_check and respond spans, their Clef and Gemini calls and costs](docs/img/langfuse-l1-trace.png)

**What to look at**: [`SupportRouting.java`](l1-copilot/backend/src/main/java/io/github/mikel0ne/l1copilot/agent/SupportRouting.java) (every
routing decision as a pure function), [`RouterActions.java`](l1-copilot/backend/src/main/java/io/github/mikel0ne/l1copilot/agent/node/RouterActions.java)
(buttons and cards, never parsed from text),
[`SecurityInjectionTest.java`](l1-copilot/backend/src/test/java/io/github/mikel0ne/l1copilot/agent/SecurityInjectionTest.java),
[`FooledLayersTest.java`](l1-copilot/backend/src/test/java/io/github/mikel0ne/l1copilot/agent/FooledLayersTest.java),
[`ParallelConfirmationTest.java`](l1-copilot/backend/src/test/java/io/github/mikel0ne/l1copilot/agent/ParallelConfirmationTest.java) and the ADRs 3 and 4 in
[`adr.md`](l1-copilot/docs/adr.md).

## 3. AutoOps MCP server

[AutoOps](autoops/README.md) is an MCP server, not a chatbot: the assistant a developer already uses does the
reasoning, and the server gives it facts from the cluster instead of guesses. Built on the **Spring AI MCP
Server** over **Streamable HTTP**, so it works with any MCP client (Claude Code, GitHub Copilot); the repo
ships a [`.mcp.json`](.mcp.json) for Claude Code.

- **Live pod state** (`diagnose_pod` returns a one-call dossier), **history from Loki** (`query_logs`) and **docs search** (`search_docs`, the
  corrective RAG above). [All the tools](autoops/README.md#mcp-tools).
- **Read-only by RBAC, not by convention**: the ServiceAccount can get and list pods, logs, events and workloads, and nothing else.
  Secrets and ConfigMaps are left out.
- **Closed by default**: `/mcp` and `/admin/*` need a token header, and stay shut when none is configured.
- **Log lines are untrusted input**: a namespace allowlist in code, credentials redacted, and logs returned marked as data. The
  [threat model](autoops/docs/threat-model.md) says what that solves and what it does not.

![Claude Code with Opus asks why payments-api keeps failing, calls six AutoOps tools including diagnose_pod, finds the missing PAYMENTS_DB_URL variable in the log and gives the commands to fix it](docs/img/autoops-diagnose-session.gif)

A real Claude Code session, [rendered from its transcript](autoops/README.md#a-real-session) with only the `diagnose_pod` result shown, trimmed.

**What to look at**: [`rbac-autoops.yaml`](infra/rbac-autoops.yaml) (with the `kubectl auth can-i` checks that must answer no),
[`KubernetesTools.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/tools/KubernetesTools.java),
[`ObservabilityTools.java`](autoops/backend/src/main/java/io/github/mikel0ne/autoops/tools/ObservabilityTools.java),
[`ToolSafetyTest.java`](autoops/backend/src/test/java/io/github/mikel0ne/autoops/tools/ToolSafetyTest.java) and the ADRs 001, 006 and 008 in
[`adr.md`](autoops/docs/adr.md).

## Platform

Both applications share one platform on k3s: a **single generic Helm chart** ([`infra/charts/generic-app`](infra/charts/generic-app))
deploys every backend, frontend and Wiki.js from a values file each. **CI** ([`ci.yml`](.github/workflows/ci.yml)) builds and tests both
backends and frontends, renders the chart against every values file, runs ShellCheck, and checks the evaluation thresholds. A
[weekly workflow](.github/workflows/evals.yml) measures the router again when an API key is configured. AutoOps can diagnose the L1 Copilot
pods and indexes this repository's docs, so the projects double as each other's test bed.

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
            rr[Backup reranker<br/>Horizon small]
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
    lbe -- safety judge --> clef
```

## Evaluation

A single pass rate hides what matters, so every LLM component is measured on its own, by kind of input and by what
each failure would cause. Every number comes from a saved run in [`scripts/eval/results`](scripts/eval/results).

<!-- refresh after router/RAG changes: every figure below comes from `eval_report.py --publish` -->

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/evals-scorecard-dark.svg">
  <img alt="Pass rate of each LLM component on normal requests, messy input, attacks, knowing when to stop and output format" src="docs/img/evals-scorecard-light.svg">
</picture>

- **[The full report](https://mikel0ne.github.io/ai-platform-portfolio/)** (in Spanish, one self-contained HTML page): every case with its
  expected and actual answer, failures sorted by severity, before and after of each change, and several models side by side.
- **[Evaluation in detail](docs/evaluation.md)**: confusion matrices, the RAG stage by stage, the search designs, the safety judge, how it is
  measured, and the limits of the numbers.

[![First page of the report: what works, what improved, what fails, and the pass rate of each component by type of test](docs/img/evals-report.png)](https://mikel0ne.github.io/ai-platform-portfolio/)

### What the evaluations caught

| Found | Changed | Before | After |
|---|---|---|---|
| The reply writer leaked its own reasoning to the customer | One more level of thinking; a prompt rule did not fix it | 9 of 13 cases always right | 13 of 13 |
| The safety judge blocked ordinary customers | Two better prompts, each with its own threshold | 3 of 60 blocked, 51 of 60 attacks caught | 1 of 60 blocked, 49 of 60 caught |
| Some RAG answers arrived with words cut in two by the streaming parser | Chunks are joined before the library sees them | 7 of 44 answers | 0 of 44 |
| Query variants added cost, not quality | Removed | 4.1 LLM calls per question | 2.8 |
| In a question that asks two things, one hides the other | Each missing part gets its own search | 3.1 LLM calls per question of that kind, 24 of 31 right | 2.5 calls, 25 right |
| The verifier stopped customers who had just picked an order | It is told what they were asked, and runs on a decision model | 24 of 35 cases right | 34 of 35 |
| An English reranker ranked Spanish documents worse than no reranker | More weight to the vectors, and a reranker trained on Spanish too | Right section first: 72 of 238 | 132 of 238, with the same vectors |

The safety judge is clearly kinder to ordinary customers: on the messages it was tuned with it blocks none instead of 9 of 56 (p = .004), and
still catches 69 of 74 attacks instead of 68. The blind set goes the same way (1 of 60 blocked instead of 3), and the two attacks it gives up there, 49 of 60 instead of 51, ask for another
customer's data or orders, which the database query never hands over. What gets past it
[still meets](docs/evaluation.md#the-safety-judge-attacks-caught-against-customers-blocked) the router, the verifier, a confirmation and
queries scoped to the signed-in user.

**Whole conversations.** Against the real models and a database, all 29 customers end up with what they asked for, and none of the 20 attacks
that the safety judge did not flag changed anything or got anyone else's data. The first run, with 23 of 29, is what paid for the effort:
three of its six failures were bugs, now fixed and checked on those same conversations (one answered about the mouse when asked to return the monitor).
The other three cases expected a ticket draft before the assistant had the detail it asks for by design, and were corrected.

**Limits.** The cases are invented and the sets small. Next: more human labels for the RAG's groundedness judge, on real mistakes.

## Articles

- [Corrective RAG in Java with LangGraph4j](https://mikel0ne.github.io/ai-platform-portfolio/articles/corrective-rag-java-langgraph4j.html) · [en español](https://mikel0ne.github.io/ai-platform-portfolio/articles/corrective-rag.es.html):
  the graph, and which steps earned their cost.
- [Test your agent as if the LLM had already been fooled](https://mikel0ne.github.io/ai-platform-portfolio/articles/security-tests-assume-the-llm-is-fooled.html) · [en español](https://mikel0ne.github.io/ai-platform-portfolio/articles/seguridad-llm-enganado.es.html):
  security tests with mocked models, on every build.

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

Versions and deploy flags are in [`infra/INFRA.md`](infra/INFRA.md).

## Repository layout

```
autoops/        AutoOps MCP and the corrective RAG: backend (Spring Boot), frontend (Angular), docs, sample corpus
l1-copilot/     L1 Support Copilot: backend (Spring Boot), frontend (Angular), docs, DB scripts
platform-commons/  Spring-free library shared by both backends: LLM response cache, retries, Langfuse tracing and experiments
infra/          Shared platform: generic Helm chart, values per app, Weaviate, Loki, RBAC, scripts
docker/         Shared Dockerfiles (backend, frontend) and nginx config
wiki/           Wiki.js content (an extra RAG source) and its seeding scripts
docs/           The evaluation in detail, the report, judge analyses and the images of this README
scripts/        Local start/stop of the L1 Copilot, verify-in-docker, and the scripts that regenerate the README media
.github/        CI (backends, frontends, Helm chart and shell scripts) and Dependabot
```

## Notes

- **Internal docs are in Spanish**, except the ADRs and the threat model. Architecture docs and infrastructure guides live in each project's
  `docs/` folder and in [`infra/INFRA.md`](infra/INFRA.md). Code, scripts, configuration and READMEs are in English.
- **Product language is Spanish.** The L1 support workflow talks to Spanish-speaking customers and the RAG's documents are in
  Spanish, so LLM prompts, UI texts and demo data are in Spanish.
- **Synthetic demo data.** The RAG corpus (`autoops/corpus`), the wiki pages (`wiki/content`), the
  e-commerce seed (orders, users, tickets) and the FAQ are invented for the demo. No real company data.
- **AI-generated avatars.** The two demo user pictures in `l1-copilot/frontend/src/assets/avatars` were
  generated with an AI image tool; they do not depict real people.
- Built in June 2026 and reworked in November 2026 (English translation, security hardening, refactors, dependency upgrades, CI). Commit dates are the real ones.

## License

[MIT](LICENSE)
