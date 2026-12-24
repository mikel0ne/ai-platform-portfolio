# Architecture decisions

English version of the decision records in
[`arquitectura/02-arquitectura-sistema.md`](arquitectura/02-arquitectura-sistema.md) (Spanish). The numbers match.

## ADR-1: a LangGraph4j graph, not LangChain4j chains

- **Decision.** The conversation flow is a `StateGraph` with conditional edges and cycles.
- **Why.** The central requirement is handling ambiguity by going back: ask, wait and resume. Linear chains model neither cycles
  nor shared mutable state.

## ADR-2: one HTTP turn is one graph invocation

- **Decision.** Every user message is a `graph.invoke(...)` whose `threadId` is the conversation. The graph always reaches `END`,
  with an answer or with a question.
- **Why.** It fits REST's request/response model, holds no thread while waiting for the user, and the checkpointer makes
  resuming trivial. Discarded: `interruptBefore` with `update_state`, more powerful and needlessly complex here.

## ADR-3: the LLM classifies, the code decides

- **Decision.** The router uses the LLM only to produce a label and a few slots, as structured output. The conditional edges
  (`SupportRouting`) are Java `switch` statements over that label, and the business rules (can this order be cancelled?) live in
  the domain services.
- **Why.** Determinism, security, and tests that need no LLM.
- **Consequences.** This is an *agentic workflow*, not an autonomous agent: the model never picks a tool nor the next step. New
  capabilities need a new intent and new code; in return, the set of things a manipulated model can cause is known and testable.

## ADR-4: the `userId` is out of the LLM's reach

- **Decision.** The `userId` comes from the HTTP session, is stored in the graph state, and the tools read it from there. It is
  never extracted from the user's text.
- **Why.** So that a malicious prompt ("show me the orders of user u-999") cannot cross data between users.

## ADR-5: H2 in development, PostgreSQL when deployed

- **Decision.** The `dev` profile uses in-memory H2 with seed data; `prod` uses PostgreSQL. One set of Flyway migrations creates
  the schema in both. Only the seed is separate per dialect, because its date arithmetic is not portable.
- **Why.** Local start without dependencies, realism in Kubernetes, and a database that already has data gets new columns without
  a reseed.
- **Accepted limit.** H2 is not PostgreSQL: what depends on the engine (row locks, the unique key behind the tickets) is tested on
  both, with Testcontainers for PostgreSQL.

## ADR-6: conversation memory in the process

- **Decision.** An in-memory checkpointer (`BoundedMemorySaver`), capped at 1,000 conversations and 10 checkpoints each.
- **Why.** Enough for a single-replica prototype.
- **Accepted limits.** Conversations are lost on restart, and a second replica would not see them. The lock that serialises the
  turns of a conversation (`ConversationTurns`) has the same scope. The effects do not depend on either: a ticket carries a
  unique key and an order is locked in the database. The extension point is a `BaseCheckpointSaver` over PostgreSQL.
