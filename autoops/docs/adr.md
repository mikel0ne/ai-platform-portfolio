# Architecture decisions

English version of the decision records in
[`arquitectura/02-arquitectura-sistema.md`](arquitectura/02-arquitectura-sistema.md) (Spanish), which holds the full
detail. The numbers match.

## ADR-001: the product is an MCP server, not a copilot

- **Context.** An earlier design was a closed copilot: Angular frontend, a gateway with JWT and history, and an agent
  with its own router and a loop to generate and validate YAML. The real goal is to debug the runtime **from Claude Code or
  GitHub Copilot**.
- **Decision.** Build an MCP server that exposes tools. The client brings the reasoning and the UI.
- **Consequences.** The copilot frontend, the gateway, the conversational graph and the YAML loop disappear. Any MCP
  client can use the result, and there is much less to operate.

## ADR-002: one application, two fronts over a shared RAG core

- **Decision.** One Spring Boot application exposes MCP (main front) and a search chat (secondary front) over the same
  `RagService`. The Kubernetes and log tools are MCP only.
- **Why.** The RAG logic exists once, and the chat makes it usable without an MCP client at almost no cost.
- **Consequences.** The chat needs a server-side LLM to write the answer; the MCP tool does not write one.

## ADR-003: LLM and embeddings behind an interface, Gemini by default

- **Decision.** The code depends on LangChain4j's `EmbeddingModel` and `ChatModel`; the provider is configuration
  (`autoops.llm.provider`).
- **Why.** Google AI Studio has a free tier, and the abstraction avoids tying the code to one vendor.

## ADR-004: Spring AI for the MCP protocol, LangChain4j for the RAG

- **Context.** LangChain4j's MCP module is a client; it does not build servers.
- **Decision.** Spring AI's MCP Server, which wraps the official Java SDK, publishes the `@Tool` methods. LangChain4j works
  inside the tools as the RAG engine.
- **Consequences.** Two libraries with separate roles in one Spring project.

## ADR-005: Weaviate as the vector store, through its raw client

- **Decision.** Embeddings and search live in Weaviate, not in PostgreSQL with pgvector. `WeaviateGateway` uses the official
  `io.weaviate:client`, not LangChain4j's `WeaviateEmbeddingStore`.
- **Why.** Weaviate has hybrid search (BM25 + vector) built in, but `WeaviateEmbeddingStore` does not expose it: only
  plain vector search. Asking for it needs the raw client.
- **Consequences.** One more piece of infrastructure and a hand-built query, in exchange for the features the design
  depends on.

## ADR-006: read-only access to the cluster

- **Decision.** Strictly read-only RBAC, without Secrets, and no tool that writes.
- **Why.** AutoOps can be wrong when it *describes* something, but it cannot break anything. What it may still leak or relay is in
  the [threat model](threat-model.md).

## ADR-007: corrective RAG (CRAG) as a LangGraph4j subgraph

- **Decision.** `search_docs` is not one search: it runs a bounded **loop** of retrieve, grade, and, when the evidence is
  weak, rewrite and retry. The flow is cyclic, so it is a LangGraph4j graph.
- **Why.** The RAG has to check whether its results are good and react. An internal LLM does the grading, because the raw
  reranker score is not a reliable proxy for relevance; each retry also **widens `k`** instead of only changing the
  words.
- **Consequences.** The server uses a small internal LLM, separate from the client's reasoning.

## ADR-008: Streamable HTTP as the MCP transport

- **Decision.** MCP over Streamable HTTP, in the cluster (where the read-only ServiceAccount is) and locally.
- **Context.** The first deployment used the legacy SSE transport. Without keep-alive, Node-based clients (Claude Code, Copilot)
  dropped the connection after about 5 idle minutes and had to be restarted by hand. Streamable HTTP with a 20 s keep-alive
  removed the cause.
- **Consequences.** The Ingress routes `/mcp`, and the client sends the `X-MCP-Token` header. `/search` has no authentication:
  it is a local demo.

## ADR-009: aggregated logs through Loki, next to `pod_logs`

- **Context.** `pod_logs` sees only the live log of one pod. There was no way to correlate several pods over a time window,
  although Loki already received every log of the cluster.
- **Decision.** A `query_logs` tool that builds a LogQL query from structured filters. The window is relative
  (`windowMinutes`) or exact (`from`/`to`, ISO-8601 with milliseconds).
- **Consequences.** Loki does not know Kubernetes permissions, so the namespaces it may be asked about are limited in code.

## ADR-010: multi-source ingestion and hybrid chunking

- **Context.** Ingestion read only local Markdown, with little metadata: no Git repositories, no citations with title and URL.
- **Decision.**
  1. A `DocumentSource` abstraction with three implementations: local Markdown, GitHub (through its API, without cloning) and
     Wiki.js (GraphQL).
  2. Hybrid chunking: split by heading, keep the full breadcrumb as metadata, and pack paragraphs up to a target size; only an
     oversized paragraph goes through the recursive splitter.
  3. ~~A neighbour window stored in each chunk.~~ Superseded by ADR-011.
  4. Richer metadata: title, URL with anchor, origin, parent document and hash.
  5. Different embedding task types for indexing and for querying. *`gemini-embedding-2` ignores them: see ADR-016.*
- **Out of scope on purpose.** A service's source code. A diagnosis needs the code **as deployed now**, not a pre-embedded copy
  that ages; if needed it would be a live tool.
- **Consequences.** A schema change in Weaviate, so a full reindex.

## ADR-011: section auto-merging at query time, instead of a stored neighbour window

- **Context.** The window of ADR-010 stored each text about three times, crossed section boundaries, and made the grader judge
  text that belonged to a neighbour. Expansion then jumped to the whole document past an arbitrary character count.
- **Decision.** Embed and store only the chunk itself. Record the size of its section at ingestion, and let the `expand` node
  merge relevant chunks into their **section**, never the document, according to that size and to how many hits fell in it.
- **Consequences.** A full reindex. In exchange: no duplicated text, no bleed between sections, a grader that judges clean text,
  and an expansion that is deterministic and bounded.
- **Simplified later.** There were three sizes, and a very large section got less context than a medium one. Now a section of up to 8,000
  characters is returned whole, and a larger one gives each hit with its neighbours. On the saved evidence the expected
  facts were the same, for 6 to 8 % more text.

## ADR-012: the reranker votes, and code writes the citations

*The vote of the reranker is superseded by ADR-013; the weight and the citations stand.*

- **Context.** The cross-encoder in the cluster only knows English and pushed the right section of these Spanish documents down.
  Separately, the writer copied a file name from the example in its own prompt as if it were the source.
- **Decision.**
  1. A cross-encoder (`bge-reranker-base`, hosted) scores the first ten results, and its order is merged with the
     order of the search by reciprocal rank fusion. It never has the last word, and when it fails the search order stands.
  2. Hybrid search weighs vectors a little more (`alpha` 0.65).
  3. The writer cites fragment numbers. Code turns each number into its document and drops the ones that do not exist.
- **Evidence.** On 238 questions generated from the documentation, the right section reaches the top five in 192 instead of 177
  (17 gained, 2 lost). Almost all of it comes from the new weight: on top of it, the vote gains 6 and loses 4, which leaves
  it level. Letting the reranker decide is worse (175).
- **Consequences.** About 0.4 s and one more external call per search.

## ADR-013: a self-hosted reranker decides, with Gemini behind it

*The order of the rerankers and the Gemini backup are superseded by ADR-015.*

- **Context.** The first reranker, `ms-marco-MiniLM-L-6-v2`, came with the Weaviate module and was the natural starting point. The answers looked good, and only
  an evaluation stage by stage showed that it pushed the right section down: it knows English, and these documents are in Spanish. The vote of
  `bge-reranker-base` that replaced it added almost nothing (6 gained, 4 lost), that model is not trained for Spanish either, and it depended on
  the daily quota of a hosted service.
- **Decision.**
  1. Horizon small, an open cross-encoder of 141 million parameters whose training languages include Spanish, runs in the cluster on
     CPU, reads title, section and text of the first ten results, and its order is final.
  2. If it is down, fails, is too busy or takes more than 15 seconds, Gemini orders them. If that fails too, the search order stands.
  3. After five failures in a row Horizon is skipped for 30 seconds (a full queue does not count), and Gemini is called at most
     100 times a day, so a hung service does not hold every search for 15 seconds and the backup cannot spend the whole quota.
- **Evidence.** On the same 238 questions the right section comes first in 132 instead of 109 (42 gained, 19 lost, p = .004). In the top
  five it is level (193 instead of 190). Giving it a vote measured 120 and 196. Those vectors were not the ones the
  app uses; with them (`gemini-embedding-2`, measured later) the improvement is clear in both: 134 instead of 99 first and 195 instead of 177 in the
  top five, both p < .001. It reaches the answer: in the 24 questions where the reranker changes whether the right section is in the top five, right answers
  go from 18 to 24 with none lost (p = .03). On the other 48 measured they stay level (2 gained, 3 lost).
- **Consequences.** Ordering takes about 2.6 s per search on the laptop (p95 3.8 s), 650 MB of memory and up to four cores while it works. It answers one
  request at a time, so under load some searches are ordered by Gemini and spend its quota.

## ADR-014: a compound question is searched part by part, and only when a part is missing

*Superseded by ADR-020: the question is now split before the first search.*

- **Context.** A question that asks for two things becomes one vector, and the reranker reads it whole: one half hides the other. On 111 compound
  questions both sections reached the model in 30. The rewrite recovered many of them, one more model call each time.
- **Decision.** The first retry of a question of several parts gives each missing part its own search and its own reranking (three at most), with no
  model call. The grader has already named the parts and said which are missing. A second retry rewrites, as before.
  What the grader had approved stays in front and the parts take turns after it, each bringing three to five chunks nobody else brought:
  `(k-max - approved) / parts`, within those limits. If both do not fit in `k-max`, the last approved chunks are dropped.
- **Alternatives.** Splitting before the first search needs a model call on every question, most of which are single. Splitting by punctuation or by "and" breaks
  with the language and with ordinary sentences. Query variants keep both halves in each sentence, so they do not separate them.
- **Evidence.** With a grader that misses nothing, both sections reach the model in 81 of 111. In the whole loop, over 31 questions, model calls go from
  3.1 to 2.5 per question, and right answers from 24 to 25 with none lost.
- **Consequences.** A retry of a compound question costs up to three searches and three rerankings, about 2.6 s each on this laptop, instead of one model call and
  one reranking. When the grader accepts half an answer as complete, nothing is searched.

## ADR-015: `gemini-decision-2` reranks, the self-hosted model is the backup

- **Context.** Horizon small does not read code well: when the passage with the answer is a command, a table or a diagram it often leaves it
  down. Cleaning the markup and storing descriptions of the code did not improve it.
- **Decision.**
  1. `gemini-decision-2` gets the question and the ten passages in one call, with one yes/no question per passage, and P(yes) orders them.
  2. On a 429, a timeout (3 s) or any other failure Horizon small orders them at once, with no retry; if it fails too, the search order stands.
  3. The language-model reranker (`gemini-3.1-flash-lite`, a prompt and a daily cap) is removed: it would only act with both down, and it
     spent the quota of the chat fallback model.
- **Evidence.** On the 238 generated questions the right section comes first in 151 instead of 134 with Horizon (43 gained, 26 lost,
  p = .053) and is in the top five in 200 instead of 195 (9 gained, 4 lost, p = .27). Where the answer is in code (86), first in 65 instead
  of 48. On the 33 hard questions: 28 and 28 first, 32 and 30 in the top five. p99 of the call, 0.7 s.
- **Not confirmed.** The model was chosen on these same questions, among several candidates: the gain has to be measured again on new ones,
  and its effect on the final answer has not been measured. The evaluation harness still runs Horizon alone.
- **Consequences.** Each reranking spends one request of a quota shared with the verifier and the safety judge of L1 Copilot, and the
  passages go to Google (the grader already sends them). Beyond the per-minute limit of the free tier, searches are ordered by Horizon.

## ADR-016: wider retries, a retry on a low score, and the embedding format Google documents

*Point 3, the retry on a low score, is superseded by ADR-020: it only applies when the chat model grades.*

- **Context.** With badly phrased questions the first search is what fails: the right section is among the ten candidates in 42 of 72. The grader does not
  always notice, a retry read ten candidates again and cut them before ordering them, and the vectors were built without the format that
  `gemini-embedding-2` expects.
- **Decision.**
  1. The first search keeps 10 candidates, the first retry 20 and the second 25 (30 until it was lowered), also in the search of each missing part. Everything merged is ordered; nothing is cut before.
  2. The scores of `gemini-decision-2` are kept for the rest of the question, because it is always asked about the original one: a retry sends only the new
     chunks. If it fails, Horizon scores all of them: scores of the two are never mixed in one order.
  3. It also retries when the grader is satisfied but the best score is below 0.65 (0.5 until it was raised). Only when `gemini-decision-2` gave the order; otherwise the grader alone decides.
     What the grader had accepted is kept: such a retry can add chunks, never take the answer away. The cap is still two retries.
  4. A question is embedded as `task: search result | query: …` and a chunk as `title: <heading path> | text: …`, `none` without a title. Only for
     `gemini-embedding-2`, which does not take a task type, so none is sent to it. The stored text and the keyword query do not change.
- **Evidence.** Search only: questions whose right section is among the first N, with the plain text and with the documented format on both sides.

  | Questions | 10 | 20 | 30 |
  |---|---|---|---|
  | Badly phrased (72) | 42 → 46 | 47 → 55 | 54 → 58 |
  | Well phrased (72) | 62 → 58 | 66 → 67 | 68 → 69 |
  | Hard, by hand (33) | 28 → 32 | 30 → 32 | 32 → 32 |
  | Generated (238) | 205 → 200 | 219 → 220 | 227 → 226 |

  The other task Google documents for a question, `task: question answering`, was measured with the same documents on the
  first three sets (177 questions) and is no better: the section is among the first ten in 135 instead of 136 (2 gained, 3 lost),
  and in the top five after `gemini-decision-2` in 132 instead of 133. The prefix stays.

  On six badly phrased questions whose section was lost, the grader alone notices four, and together with the score, five (graded with Gemma, not with the deployed model). One call with 30 passages took 0.5 s, against a timeout of 3 s.
- **Threshold raised from 0.5 to 0.65.** Checked on cases not used to choose it: 3 more failed searches are detected, for 1 more false alarm in 348.
- **Measured after deploying (2026-12-30), with `gemini-3.5-flash-lite` as the grader and the threshold at 0.5.**
  - Of the 72 badly phrased questions, 27 do not have the marked section among the five chunks read. A retry is asked for in 6 of those 27 (the grader in 6,
    the low score in 5 of the same 6) and in 2 of the other 45. In most of the 21 left alone the grader accepts another section, and often the answer is right.
  - Right answers, by the automatic checks: 49 without retries, 51 with them (2 gained, 0 lost, p = 0.50). An effect this small is not told apart from chance.
  - If every lost question were retried, repeating the same question with 20 and then 30 candidates would bring the section into what is read in 13 of 27, and a
    question rewritten by hand in 24. The width helps, but the retry is rarely asked for: that is the limit now.
- **Not confirmed.** The format gains with badly phrased questions and loses a little in the first ten with well-phrased ones. The effect on the answers of the other question sets is not measured.
- **Consequences.** The whole index has to be ingested again after deploying (done: 685 chunks). Horizon, when it stands in, reads up to about 40 chunks in the last retry: at about 0.26 s each that
  is close to its 15 s limit, and past it the search order stands.

## ADR-017: the retry rewrite names the concept and searches in Spanish and English

- **Context.** A badly phrased question often lacks the technical name of what it asks about, and part of the documentation is in English,
  where not even the well-phrased Spanish question finds it. The previous rewrite only tidied up the wording.
- **Decision.** The rewrite receives the section titles of the chunks already read, infers the name of the concept, uses a name from those
  titles only if it means exactly that, and returns two lines: the question in Spanish and in English. Both are searched, everything is
  merged with what was already found and ordered against the original question.
- **Evidence.** 60 new questions, with the deployed embeddings, reranker and chat model; the first search misses 12. Found by the first
  retry among the 8 chunks read: same question 2, previous prompt 3, previous prompt plus its translation 6, new prompt with its Spanish
  line alone 6, with both lines 10. Against the previous prompt, 7 gained and none lost (p = .016); against the previous prompt plus
  translation, 4 gained (p = .12, not shown). One of the 10 was found by a wrong name. One sample per prompt.
- **Not confirmed.** Only 3 of those 12 questions trigger a retry in the whole loop. Three words of the prompt changed after measuring
  («técnico» to «especializado», so that the prompt does not assume what the documentation is about). The second retry was not measured.
- **Removed.** The query variants before the first search, off since they measured no better.
- **Consequences.** A retry with a rewrite makes one more embedding request and search, and gives the reranker up to twice as many new chunks.

## ADR-018: the writer always answers, and a judge only lowers the confidence

- **Context.** The writer prompt gave it a way out («la documentación interna no cubre esto») and the deployed model took it with the answer in
  front of it: of 10 badly phrased questions it failed having the passage, 5 were refusals.
- **Decision.**
  1. The prompt no longer offers that exit: the writer gives the best answer the passages allow, only from them, and says what a fact refers to when it is
     about something else. The code still refuses without calling the writer when the search finds nothing, and still honours a `[0]`.
  2. After writing, `gemini-decision-1` gets the question, the same passages and the answer without its citation numbers, and is asked two things in one call:
     whether everything in the answer comes from the passages, and whether it gives the reader what the question asked for, all of it. If either fails, the
     confidence drops to `low`. The answer and its sources are shown the same, `/search` says which of the two it was in `doubt` (`unsupported` wins),
     and the chat words the label accordingly.
  3. What that model is sure of ends there. Only when it doubts is `gemini-decision-2` asked the same, and it settles the check in doubt, not the other one:

     | `gemini-decision-1` | Fails | Asks `gemini-decision-2` | Passes |
     |---|---|---|---|
     | Comes from the passages | below 0.7 | 0.7 to 0.9: fails below 0.3 | 0.9 or more |
     | Answers the question | below 0.3 | 0.3 to 0.93: fails below 0.5 | 0.93 or more |

  4. When the search split the question in two or three parts (ADR-020), the same call, still with the whole question, carries one more question per part: whether the answer gives
     exactly what that part asks, something close or nothing. The worst part then takes the place of the second check, with the same limits and cut-offs in both models. A
     question with one part is judged as before.
  5. If `gemini-decision-2` fails or takes over 3 s, `gemini-decision-1` decides alone, with cut-offs of 0.7 and 0.4. If `gemini-decision-1` is the one that fails,
     `gemini-decision-2` judges alone, with 0.3 and 0.5. Without either, the confidence stays as the search left it. No model is asked when the confidence is already `low`.
- **Why two steps.** `gemini-decision-2` judges better, but it shares its quota per minute with the reranker. Asked only in the doubtful cases it was needed for 26 of 188
  right answers in one set of new questions and 38 of 141 in the other, and the result is as good as asking it always, with no more right answers marked by mistake.
- **Alternatives.** Letting the judge withhold the answer: a mistake of the judge would hide a good answer. Sharing the client with L1 Copilot:
  `platform-commons` is Spring-free and both clients use Spring's `RestClient`; inside AutoOps the reranker and the judge share one.
- **Evidence.** 291 saved answers, with their labels fixed before asking. Wording and cut-off chosen on one half of the questions, then applied to the other:

  | Cut-off chosen on one half / the other half | `gemini-decision-2`, 0.3 | `gemini-decision-1`, 0.7 |
  |---|---|---|
  | Right answers marked as unreliable | 2 of 108 / 0 of 67 | 1 of 108 / 0 of 67 |
  | Figure changed or sentence added | 24 of 24 / 21 of 22 | 24 of 24 / 21 of 22 |
  | Small change: a negation, a name, a condition | 16 of 17 / 12 of 14 | 14 of 17 / 12 of 14 |
  | Right answer over passages without the fact | 8 of 8 / 7 of 7 | 7 of 8 / 7 of 7 |
  | Invented by hand | 7 of 7 / 5 of 5 | 7 of 7 / 2 of 5 |
  | Real answers that say of one thing what the passages say of another | 5 of 5 / 6 of 7 | 4 of 5 / 5 of 7 |
  | **All the unsupported ones** | **60 of 61 / 51 of 55** | **56 of 61 / 47 of 55** |

  Each model has its own cut-off: at 0.7 `gemini-decision-2` would mark 15 of those 175 right answers.

  Asking `gemini-decision-2` when `gemini-decision-1` says 0.7 to 0.9 finds 59 of 61 and 50 of 55 (109 of 116 in all, against 103), with the same right answer marked,
  1 of 175. It adds the call in only 4 of those 175, because in the other 4 doubtful ones the second question asks for it anyway. What it gains was made on purpose: of the
  12 real unsupported answers it finds 9, the same as `gemini-decision-1` alone. Widening the doubt up to 0.97 finds all 12 only with a stricter cut (0.5), marks 5 right answers
  and asks about 65 of the 175, so it stays at 0.9. The band was chosen with both halves in view.

  The second question, with the same wording for both models, on two sets of new questions labelled before asking. The limits of the doubt (0.3 and 0.93) were fixed on earlier
  answers, the 301 among them, and before asking about the 192:

  | Marked as not answering | 301: decision-1 (0.4) / decision-2 (0.5) / **two steps** | 192: decision-1 (0.4) / decision-2 (0.5) / **two steps** |
  |---|---|---|
  | Right and complete answers (wrongly) | 3 / 5 / **5** of 188 | 2 / 10 / **7** of 141 |
  | Answer to something else | 36 / 45 / **44** of 47 | 26 / 33 / **33** of 35 |
  | Incomplete answers | 7 / 8 / **8** of 11 | 8 / 10 / **10** of 10 |
  | Half of a double question | 30 / 30 / **30** of 30 | |
  | Answers that say it is not there | 25 / 25 / **25** of 25 | 6 / 6 / **6** of 6 |

  The cut of 0.5 for `gemini-decision-2` in the doubtful cases was settled with the 192 in view; at 0.4 the two steps mark 5 right answers of 141 and find 40 of the 45 wrong ones
  instead of 43. On 234 older answers, the ones that served to choose the wording, it is weaker: 43 of 59 answers to something else and 14 of 25 incomplete ones, with 8 of 150 right ones
  marked, and it asks `gemini-decision-2` about 68 of those 150.

  Asking part by part was measured on 155 double questions, all with two parts, with the wording and the cut-offs fixed on one half before asking about the other. Both columns are
  the two steps:

  | Marked as not answering | Other half: whole question / **by parts** | All 155: whole question / **by parts** |
  |---|---|---|
  | Right and complete answers (wrongly) | 0 / **1** of 44 | 3 / **6** of 80 |
  | One part missed by the writer itself | 8 / **11** of 13 | 11 / **15** of 18 |
  | One part replaced or dropped by hand | 22 / **22** of 22 | 37 / **37** of 37 |
  | Partial answers | 10 / **10** of 10 | 20 / **20** of 20 |

  It finds more of the writer's misses and marks some more right answers, and it asks `gemini-decision-2` about 18 of the 80 right ones instead of 6. A separate call per part did about the same
  (16 of 18 misses, 4 of 80 right ones marked), but it repeats the passages in every call and asks `gemini-decision-2` about 43 of those 80.

  Adding it does not move the first question: with `gemini-decision-1`, on 199 identical inputs the probability of support was the same to four decimals. The call takes 0.45 s
  (median; p99 1 s) and about 2,000 tokens.
- **Limits.** The second question still misses some answers to something else and some incomplete ones, so a high confidence does not
  say the question is answered. Most of the unsupported answers were made on purpose, and there are only 12 real ones. Part of both second halves had
  been seen before the cut-offs were fixed. The two steps were computed from saved answers of both models, not from the running application.
  The questions by parts were measured without the first check in the call, never with three parts, and with only 18 misses of the writer itself, 14 of them built by joining two saved answers to single questions.
- **Consequences.** One more request per `/search` answer, from the quota that `gemini-decision-1` shares with the splitting and the grading, and in the doubtful ones another
  from the quota that `gemini-decision-2` shares with the reranker and L1 Copilot. `search_docs` does not write, so it is not judged.

## ADR-019: the first search also looks for the question in the other language, and eight chunks are read

- **Context.** The documentation is partly in Spanish and partly in English, and a question in one language seldom finds what is written in the
  other, not even when it is well phrased.
- **Decision.**
  1. Before the first search the question is translated into the other language (`rag_translate.txt`): Spanish, with or without accents, into
     English, and English into Spanish. The question and the translation take 10 candidates each, the reranker orders both lists, without repeated
     chunks, against the original question, and 8 are read instead of 5.
  2. The translation has its own model (`autoops.translation.model`, `gemini-3.1-flash-lite`), so it does not spend the daily quota of the chat
     model. It is asked once, with no retry and no backup: if it fails or its quota is spent, only the question as asked is searched.
- **Evidence.** Search and reranking only, with the deployed embeddings and `gemini-decision-2`. Questions whose right section is among the chunks
  read, before (10 candidates, 5 read) and after:

  | Question | Answer written in | Before | After |
  |---|---|---|---|
  | Spanish | English | 36 of 66 | 59 of 66 |
  | Spanish | Spanish | 40 of 51 | 44 of 51 |
  | English | Spanish | 30 of 35 | 33 of 35 |
  | English | English | 28 of 29 | 28 of 29 |

  None got worse. Reading 8 without translating gives 37, 40, 30 and 28: nearly all the gain comes from the translation.
- **Not confirmed.** The translations measured were made in batches at temperature 0 and with a prompt that did not mention accents; the
  application asks for one at a time with its configured temperature. Only 51 of the 101 Spanish questions answered in Spanish were translated with
  this prompt before the daily quota ran out. The effect on the answers is not measured.
- **Consequences.** Each question makes one more model request, one more embedding and search, and the grader and the writer read three more chunks.

## ADR-020: a decision model grades, and a question that asks for several things is split before searching

- **Context.** The LLM grader read the whole question and the chunks and wrote a verdict per chunk and per part. It asked for retries nobody needed and accepted half answers.
  A question that asks for two things was searched whole first, so one half hid the other, and its parts were searched apart only if the grader noticed.
- **Decision.**
  1. **Split first.** Before anything is searched, `gemini-decision-1` says whether the question asks for several things. From a probability of 0.6 a chat model writes the parts
     (`rag_split.txt`, `autoops.question-parts.split-model`). Single questions cost one decision call and nothing else.
  2. **Each part runs the whole loop on its own**: translation, search, order, grading and retries, with up to five chunks in its first round. The findings are merged in
     turns, without repeats and up to `k-max`, and the writer reads them with the question as it was asked. Three parts at most; what exceeds them shares the last one.
  3. **`gemini-decision-1` grades**, in one call: do the chunks answer this, talk about something else, or have nothing to do with it? It searches again when
     `0.7 × P(answer) + 0.3 × best reranker score` is 0.7 or less. Without scores (another reranker gave the order) the probability decides alone.
  4. **When no retry is left** only the probability counts: above 0.5 it is an answer, whatever the score. Otherwise it is read with caution, and it is refused only if, besides, no chunk is useful.
  5. **The writer gets every chunk the reranker scored 0.02 or more.** If none reaches it and the model still sees the answer, it gets them all.
  6. **If the decision model fails or has no quota** the chat model grades as before, with its retry on a best score below 0.65. If the model that detects or the one that splits is unavailable, the question is searched whole.
- **Evidence for the grader.** Chunks saved from the first search and labelled by hand. "Missed" is a retry that was needed and not asked for. The weight and the cut were
  chosen on the first set and applied to the second.

  | Rule | Tuning (187): missed of 15 | needless of 172 | Kept aside (283): missed of 78 | needless of 205 |
  |---|---|---|---|---|
  | P(answer) alone | 1 | 16 | 6 | 7 |
  | P(answer), and always retry on a score below 0.65 | 0 | 19 | 3 | 9 |
  | **Score averaged in** | **0** | **13** | **4** | **4** |
  | Score averaged in, and always retry below 0.65 | 0 | 16 | 3 | 5 |
  | The chosen rule with `gemini-decision-2` | 0 | 13 | 3 | 4 |

  The separate threshold of 0.65 no longer earns its place and is gone from this path. It stays in the backup, where the LLM alone misses 6 of 15 and with the score 3.
  The larger model is level, also on the 222 parts of the double questions (7 and 6 needless retries of 187), and its quota is shared with the reranker and L1 Copilot.
  In the 205 covered questions kept aside, the filter of point 5 never drops the chunk with the fact (150 facts checked).
- **Evidence for the split.** The model finds all 159 double questions, with 3 false ones in 355 that do ask for two things. On the 111 double
  questions of ADR-014, both sections are read without any retry in 80, against 45 with one search. Those join two unrelated questions, and they were cut by code.
- **Removed: cutting by code.** The first version cut a question after another, or an "and" followed by a question word, and asked the decision model whether each piece stood alone.
  It found 149 of the 159, none that the model missed, and in 41 of the 49 written by people that it could cut the second piece meant nothing alone ("and who uses it?"). It was a second
  mechanism that only saved the call that writes the parts.
- **With eight chunks.** The rule was tuned with the best five, and a single question reads eight. On 109 covered questions that raises the needless retries from 4 to 7.
  All 22 questions whose answer is not in the documents still retry. An extra retry costs time and never loses what was found, so the cut stays.
- **Not confirmed.** The whole loop and the answers have not been measured with this design. The splitting prompt was read by hand on 49 double
  questions written by `gemma-4-26b`: none loses a part, and a few read oddly. `gemini-3.1-flash-lite`, the production model, had no quota left that day. It also
  translates the searches, so once its quota is spent the double questions are searched whole.
- **Consequences.** A single question makes two decision calls of about 0.3 and 0.5 s and saves the LLM grading. A double one adds the call that writes its parts and then costs about twice a single one, in time and quota: the parts
  run one after the other.
