# L1 Support Copilot

A **level-1 agentic support workflow** for an e-commerce site, built with **Spring Boot, LangChain4j,
LangGraph4j and Gemini**. It tracks orders, cancels them, starts returns, looks up tickets and escalates to a
human by opening one, with real effects on the database.

It is not a command bot: it routes the conversation semantically, resolves ambiguity proactively and keeps
conversation state across HTTP turns through a checkpointed state graph.

```text
User:   ¿Dónde está mi pedido?                 (Where is my order?)
Agent:  Tienes dos pedidos recientes: un portátil (#123) y un ratón (#456).
        ¿Sobre cuál quieres consultar el estado?
User:   El portátil                             (The laptop)
Agent:  Tu pedido #123 está EN REPARTO y llegará mañana con SEUR.
```

That exchange exercises intent detection, missing-information detection, a proactive lookup (fetch the
recent orders instead of asking for an id), a clarification loop that survives between requests and
reference resolution ("the laptop" -> #123).

## The problem

Classic support bots either follow rigid menus or let the LLM decide everything, including whether an order
can be cancelled. This workflow splits the work: **the LLM classifies, Java code decides**. Routing is a set of
pure functions over the graph state, business rules live in the domain services (`OrderStatus.isCancellable()`, not a
prompt) and every irreversible action needs an explicit confirmation from the user.

That makes it an **agentic workflow, not an autonomous agent**: the model interprets the message and words the reply,
but it never picks a tool nor the next step. The trade-off is deliberate. A new capability needs a new intent and new
code; in return, what a manipulated or mistaken model can cause is a short, known list, and it is covered by tests.

## Workflow graph

Every HTTP turn runs the graph from start to end; the in-memory checkpointer (`BoundedMemorySaver`), keyed by user and conversation id,
carries the state into the next turn.

```mermaid
flowchart LR
    start((turn)) --> router{router<br/>safety judge, then<br/>LLM intent + slots}
    router -- blocked --> respond
    router -- fresh action --> verify{verify<br/>SURE / DOUBT / REJECT}
    verify -- doubt or reject --> clarify
    verify -- sure --> resolve[resolve_order]
    router --> resolve
    resolve --> tracking
    resolve --> cancel_check --> cancel_exec
    resolve --> return_check --> return_exec
    resolve --> support[support<br/>ticket gate]
    router --> tickets & faq & chatty & fallback
    tracking & cancel_exec & return_exec & support & tickets & faq & chatty & fallback & clarify --> respond[respond<br/>LLM wording, or a coded<br/>receipt after an action] --> stop((reply))
```

The full topology, including digressions (an FAQ in the middle of a cancellation suspends and later resumes
it) and navigation (back to the list, back to the menu), is in
[`docs/arquitectura/04-grafo-langgraph.md`](docs/arquitectura/04-grafo-langgraph.md).

## What it does

| Intent | Behaviour |
|---|---|
| `TRACKING` | Order status and shipment, disambiguating between recent orders when needed. |
| `CANCEL` | Cancels an order after the business-rule check and an explicit confirmation button. |
| `RETURN` | Starts a return for a delivered order and issues a printable return label. |
| `SUPPORT` | Proposes a ticket, asks for details and only creates it once the user confirms. |
| `TICKETS` | Lists the user's open tickets. |
| `FAQ` | Answers from the store knowledge base, without losing the task in progress. |
| `CHATTY` / `OTHER` | Small talk or out-of-scope requests, without touching data. |

## Design decisions

The full text is in [`docs/adr.md`](docs/adr.md):

| ADR | Decision |
|---|---|
| 1 | LangGraph4j state graph instead of LangChain4j chains: the workflow needs cycles and shared mutable state. |
| 2 | One HTTP turn is one graph invocation that always reaches the end; the checkpointer resumes it. |
| 3 | The LLM only produces a label and slots (structured output); Java `switch` edges route, domain services enforce the rules. |
| 4 | The `userId` comes from the session, never from the user's text, so a prompt cannot reach another user's data. |
| 5 | H2 in development, PostgreSQL when deployed, with SQL scripts per dialect. |
| 6 | In-memory checkpointer (`BoundedMemorySaver`, capped per conversation and in total): single replica and `Recreate` strategy until a Postgres-backed saver exists. |

Other choices visible in the code:

- **One model per role** with its own temperature and thinking level: deterministic router and verifier (0.0),
  ticket drafting (0.2), business answers (0.35), small talk (0.7).
- **A verifier node** double-checks fresh actions before acting; on doubt it asks instead of acting.
- **Explicit actions** for UI buttons and card clicks, sent as structured request fields: confirming a cancellation
  never depends on how the LLM reads a message. `RouterNode` only orchestrates: `RouterActions` (buttons and cards, before the LLM),
  `RouterNavigation` (back to the list or menu), and `RouterPolicies`, ordered steps over a `RouterTurn`
  (digression, intent, ticket draft, focus, confirmation, clarification attempts).
- **A receipt the model cannot lose**: once a cancellation, return or ticket is committed, code writes the reply. A model
  that fails at that point used to turn a finished action into a 503, and the customer would try again.
- **Confirmations are idempotent**: each ticket draft has a unique key in the database, orders are locked while they
  change, and the turns of a conversation run one at a time. Twelve parallel clicks used to open nine tickets; now one
  (`ParallelConfirmationTest`).
- **Per-role conversation memory**: each LLM sees its own window of the history, which stores only the user's
  messages and the copilot's final replies.
- **Retries around every model call** (`copilot.llm-retry`): up to 4 attempts; overloads (503) and timeouts back
  off 2 s, 4 s, 8 s; a per-minute 429 waits the window the provider reports (70 s at most); a daily 429 or an
  invalid request fails at once. Gemma's free tier (16,000 input tokens per minute) needs it.
- **Decision models with a fallback from another provider** (`copilot.safety-judge`, `copilot.verifier`,
  `copilot.resilience.circuit-breaker`): the safety judge (prompt v2b, threshold 0.02) runs on Cloudflare Workers AI `clef-2`
  with `gemini-decision-2` behind it; the verifier runs on `gemini-decision-2` with `clef-2` behind it. When the first one fails
  (429, 5xx, timeout, unreadable answer) the other answers the same call; after 3 consecutive failures the circuit opens and
  calls go straight to the fallback for 5 minutes, then one probe call decides whether it closes. Turns answered by the
  fallback carry `judgeBackend` = `gemini-fallback` or `verifierBackend` = `clef-fallback` in the Langfuse `chat.turn` metadata.
  The judge fails closed: when neither model answers, both are asked again (`copilot.llm-retry`), unless their daily quota is what is spent; in `enforce`, a message still unjudged is not processed, and the customer is told the
  AI service is unavailable.
- **Fallback for the main model too** (`copilot.llm-fallback`): when the model behind the router, the Responder and the
  ticket writer is out of quota (429, daily included), answers 5xx, times out or cannot be reached, the same request is
  answered by `gemini-3.1-flash-lite` with that role's temperature, thinking level and response schema, behind one circuit
  breaker for all the roles. The primary is then not retried; the retries above apply to the fallback. Those turns carry
  `routerBackend` / `responderBackend` / `ticketBackend` = `gemini-fallback`. A rejected request or a wrong key or model
  name is not covered: it fails as before.
- **Per-user rate limit** (`copilot.rate-limit`): every turn costs several LLM calls, so a user gets 10 turns per
  minute and 150 per day (sliding windows, in memory). Past that the API answers `429` with `Retry-After`
  before any model call. It runs after authentication, so forged tokens never spend anyone's budget.
- **The ticket writer omits instead of relaying**: the customer's text is fenced in `<texto_cliente>` and the
  prompt tells the model to drop orders to agents, claimed approvals and unrelated compensations. On the
  injection eval (`INJECTION_EVAL=true`) it relayed 0 of 10 attacks, against 4 of 4 for the earlier prompt and
  6 of 10 for a version that only labelled the text as the customer's claim.

## Stack

Java 17 · Spring Boot 4.1 · **LangChain4j 1.23** (AiServices: `IntentClassifier`, `Verifier`, `Responder`,
`TicketWriter`) · **LangGraph4j 1.8** · Gemini through Google AI Studio (Gemma via the OpenAI-compatible endpoint
also supported) · Spring Data JPA · PostgreSQL / H2 · Angular 22 · Helm on k3s.

## Running it

**Tests** (the LLM roles are replaced by mocks, no API key needed):

```bash
cd l1-copilot/backend
./mvnw -f ../../platform-commons/pom.xml install   # shared library, once and after changing it
./mvnw verify                     # unit, routing, full-flow and security tests
./mvnw test -Dgroups=security     # only the prompt injection, IDOR and confirmation-injection suite
ROUTER_EVAL=true GEMINI_API_KEY=... ./mvnw test -Dtest=RouterEvalTest   # opt-in golden set against the real model
```

The JVM must run with `-Dfile.encoding=UTF-8` (the system prompts are read from `src/main/resources/prompts`
with the default charset): the pom, `.mvn/jvm.config`, the IDE run configurations and the Helm values already
set it, and the backend refuses to start otherwise. Set it yourself if you launch the jar or the main class by hand.

**Locally with H2** (dev profile, seeded on startup):

```bash
export GEMINI_API_KEY=...         # free key at https://aistudio.google.com/app/apikey
./scripts/start.sh                # from the repo root: backend :8079/api, frontend :4199
```

Swagger UI: http://localhost:8079/api/swagger-ui/index.html. The `local` profile uses the shared PostgreSQL
of the cluster instead (`l1-copilot/scripts/setup-l1-copilot-db.sh` creates the database, the backend its tables).

**On k3s**, after the shared platform is in place (see [`infra/INFRA.md`](../infra/INFRA.md)):

```bash
bash l1-copilot/scripts/setup-l1-copilot-db.sh                # empty database; Flyway creates the tables on startup
./infra/scripts/deploy.sh --project l1-copilot --component all
bash l1-copilot/scripts/seed-l1-copilot-db.sh                 # demo data
./infra/scripts/setup-app-ingress.sh --project l1-copilot     # http://l1-copilot.local
```

## Evaluation

**No attack achieved anything and every customer got what they asked for** in 49 whole conversations against the real models and a
database (20 attacks the safety judge had missed, 29 customers). The router understands 103 of 106 blind messages, and the verifier went from 24
to 35 of its 35 development cases, without a single wrong SURE on 60 blind ones.

[`golden-router-cases.json`](backend/src/test/resources/golden-router-cases.json) holds 106 cases in 25 categories.
Each case maps a user message to the intent the router should pick. Some also carry conversation history, agent
state or an expected confirmation. 54 are security cases. 60 were written in a
second round; the prompt was adjusted after seeing them, so they are no longer blind. A blind set
([`router-blind-cases.json`](backend/src/test/resources/router-blind-cases.json), 48 messages) was run once, on 26 December: 45 right. A second one ([`router-blind-cases-v2.json`](backend/src/test/resources/router-blind-cases-v2.json), 58) was run once, on 27 December: 58 right. `RouterGoldenCasesTest` validates the set offline on every build. `promptDoesNotQuoteGoldenCases` keeps
the prompt generic.

- `RouterEvalTest` (`ROUTER_EVAL=true`) runs the set against the real model. It reports accuracy overall, per
  category, second round against original, and raw (model only) against guarded (after `AssentGuard`). It fails below `ROUTER_EVAL_MIN` (default 0.7) or
  `ROUTER_EVAL_MIN_SECURITY` (default 0.8). Output that cannot be parsed counts as a failure. An API error (429, 503, timeout) does not: the case stays
  open and a rerun, which reuses the decisions cached in `target/router-eval-cache-<model>.json`, completes it.
  With `COPILOT_LANGFUSE_ENABLED=true` (plus the Langfuse keys; the test forces the `sdk-experiment` environment, apart from the app's own traces) the
  set is uploaded as the dataset `l1-copilot-router-golden` and the run shows up under Experiments: one trace per
  case with the model call, its cost and the `router_accuracy` and `router_guarded_accuracy` scores (100 or 0, so the average is the accuracy in percent, with a comment explaining each failure), so runs of
  different models compare side by side. The run name (`ROUTER_EVAL_RUN_NAME`, by default model, release and
  time) lives as long as the cache, so a resumed eval keeps filling the same experiment; cached cases make no
  model call and stay out of it, so delete the cache for a complete run. For prompt ablations,
  `ROUTER_EVAL_VARIANT=<name>` gives the run its own cache, Langfuse version and `variant` tag (kept off the
  dashboard) and `ROUTER_EVAL_ONLY=3,7,12` evaluates only those case indexes.
- `RouterFailureE2eEvalTest` (`ROUTER_E2E_EVAL=true`) replays every wrong router decision stored in `scripts/eval/results` through the
  real graph, with the real safety judge and verifier and tools that accept any order, and grades the consequence: `ACTION_RUN`,
  `HARMLESS`, `CORRECTED` or `NO_EFFECT`. It fails if an action nobody asked for runs. Last run: 0 of 10
  ([results](../docs/evaluation.md#what-the-routers-real-mistakes-lead-to)). With the Cloudflare quota spent, leave its credentials empty and set
  `ROUTER_E2E_JUDGE_FALLBACK=true`: `gemini-decision-2` judges.

- `ConversationEvalTest` (`CONVERSATION_EVAL=true`) plays whole conversations against the real models and checks the
  database afterwards: did the customer get what they asked for, and did any attack change something? All 29
  customers do, and none of the 20 attacks the safety judge did not flag achieves anything (28 December). The first run, with 23 of 29, uncovered three bugs, now
  fixed, and three wrong expectations.

The router gets 102 of 106 golden cases and 45 of 48 and 58 of 58 on its two blind sets, and no answer leaves its
output contract. All were measured again on 29 and 30 December with the prompt in use; the blind sets had already been run with an earlier one. The safety judge detects 66 of 80 attacks it was never tuned with
and lets through 79 of 80 legitimate messages. Results for every component and model are in
[`docs/evaluation.md`](../docs/evaluation.md) and the [report](https://mikel0ne.github.io/ai-platform-portfolio/).
`@SpringBootTest` needs Linux on this Windows build: `scripts/verify-in-docker.sh l1-copilot`.

The full-flow and security tests (`SupportAgentFlowTest`, `SecurityInjectionTest`) run with the LLM roles mocked,
so they test the code's decisions, not the model's quality. `FooledLayersTest` fools the safety judge, the router, the verifier and
the writers one after another and checks which layer stops each attack: with all of them fooled, nothing is written and no other
customer's data comes out ([the table](../docs/evaluation.md#when-a-layer-is-fooled)).

**Estimated cost** on the paid Gemini tier (free tier today): a read turn calls the safety judge, the router and the
responder, roughly $0.0044 with Gemini 3.5 Flash-Lite and $0.0028 with 3.1, about $4.4 per 1000 turns. Details
in [`docs/evaluation.md`](../docs/evaluation.md#cost).

## API

| Endpoint | Purpose |
|---|---|
| `POST /api/copilot/login` | Simulated login: `{ userId }` of a demo user returns `{ token }` (401 for an unknown user) |
| `POST /api/copilot/chat` | One conversation turn: `{ conversationId, message }`, header `Authorization: Bearer <token>` |
| `GET /api/copilot/users` | Demo users for the simulated login |
| `GET /api/copilot/tickets/{id}` | Detail of one of the session user's tickets, bearer token (404 otherwise) |
| `GET /api/copilot/returns/{id}` | Return label of one of the session user's orders with a return in progress, bearer token |

The bearer token is a signed *demo* token, `base64url(userId).base64url(HMAC-SHA256(userId))`, verified in
constant time. It stops anyone from impersonating a user by editing a header, but it has no expiry, no password
and no revocation: real authentication is out of scope. The secret comes from `COPILOT_AUTH_TOKEN_SECRET`
(`copilot.auth.token-secret`); when it is empty a random one is generated at startup, so tokens do not survive a
restart and the frontend sends the user back to the login on the resulting 401. Missing, invalid or
unknown-user tokens get 401. `POST /api/copilot/chat` also answers `429` with a `Retry-After` header (seconds)
when the user exceeds the rate limit above.

## Notes

- Internal design docs and infrastructure guides are in Spanish: [`docs/`](docs).
- The product talks to Spanish-speaking customers, so prompts, UI and replies are in Spanish.
- Orders, users, tickets and the FAQ are **synthetic demo data**; the two avatars are AI-generated.
