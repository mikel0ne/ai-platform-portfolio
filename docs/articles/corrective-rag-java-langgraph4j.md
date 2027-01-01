# Corrective RAG in Java with LangGraph4j

English · [Español](corrective-rag.es.md)

A basic RAG embeds the question, takes the five closest chunks and asks a model to answer from them. It has one flaw that no
prompt fixes: it never asks whether those five chunks were any good. Something always comes back, and it always looks related.

Corrective RAG (CRAG) adds that question. This is how I built it in Java for the internal documentation search of
AutoOps, an MCP server, with Weaviate, LangChain4j and LangGraph4j. On 77 blind questions, 70 end right from the search to the citation, and it
says it does not know in 22 of the 24 that the documents do not cover. Getting there took removing as much as adding.

> **Pending re-measurement.** These end-to-end RAG figures were measured with the design of 26 December or earlier. The prompts,
> the reranker, the embedding format and the retries have changed since, so they do not measure the current pipeline.

## Why a graph

The flow has a cycle: retrieve, judge, and if the evidence is weak, rewrite the question and try again. A chain cannot express that, and
a `while` loop can, until you want to trace each step or change one without touching the others.

```java
new StateGraph<>(CragState::new)
        .addNode("retrieve", node_async(new RetrieveNode(retriever, props)))
        .addNode("topK", node_async(new TopKNode()))
        .addNode("grade", node_async(grade))
        .addNode("expand", node_async(new ExpandNode(retriever)))
        .addNode("rewrite", node_async(rewrite))
        .addEdge(START, "retrieve")
        .addEdge("retrieve", "topK")
        .addEdge("topK", "grade")
        .addConditionalEdges("grade", edge_async(s -> {
            if (s.ungraded()) return "ok";
            if (s.sufficient() && s.confident()) return "ok";
            if (s.iterations() >= props.maxIterations()) return "ok";
            return "retry";
        }), EdgeMappings.builder().to("expand", "ok").to("rewrite", "retry").build())
        .addEdge("expand", END)
        .addEdge("rewrite", "retrieve")
        .compile();
```

The iteration cap is on the edge, in code. The grader is a model, and a loop whose exit depends on a model's opinion may not
exit.

## A step that did not earn its place, and one that had to earn it back

The first version did what most tutorials recommend: rewrite the question into variants, search with all of them, merge the lists with Reciprocal
Rank Fusion and reorder the result with a cross-encoder. Then I measured each step on its own.

The variants added calls and found nothing more, so I removed them: the first pass searches with the question alone.

The reranker taught me more. I started with the one the Weaviate module brings, `ms-marco-MiniLM-L-6-v2`: it was integrated, it ran on CPU, and reranking is what
everybody recommends. The answers were good and nothing looked wrong. The problem only appeared when I evaluated each stage on its own instead of the whole: on 33 hard
questions the search alone put the right section first in 23, and with the reranker in 16. The model was trained in English and the documents are in Spanish. The corrective loop
was covering for it.

I switched it off, tried a hosted one that added almost nothing, and compared five options on the same candidates. The winner is a small multilingual model, [Horizon
small](https://huggingface.co/Horizon-Labs/multilingual-reranker-small), which orders as well as a much larger one in a sixth of the time. On 238 generated questions, each with one right section:

| Search | Right section first | In the top 5 |
|---|---|---|
| Keywords only (BM25) | 57 | 106 |
| Vectors only | 106 | 174 |
| Hybrid, 65 % vectors | 99 | 177 |
| **Hybrid, 10 candidates reordered by Horizon small** | **134** | **195** |

The gain is clear, and it reaches the answer. In the 24 questions where the reranker changes whether the right section is in the top five, right answers went
from 18 to all 24. They were failing for lack of the information, and now they have it. On the rest the answers stay level, because the corrective loop was
already recovering many of the misses.

Since then `gemini-decision-2` decides the order and Horizon small is its backup. It did better on the same questions used to
choose it, which still has to be confirmed on new ones. The reranker figures in this article are Horizon's.

There is a second temptation with a reranker: using its score as a verdict, which needs no model call. The score says which chunk is *closer* to
the question than the others, not that the chunk answers it. When the documentation has nothing on the topic, some chunk still comes first. So a model
reads the chunks and says whether they answer. The score only tips the doubtful cases: it weighs 30 % in the decision to search again, and it never
refuses an answer or puts a caution on it by itself.

## Grade the question the user asked, not your own variants

"How do I roll back a deployment, and who approves it?" can bring back five excellent chunks about rollback. Every one of them is relevant, and half of the
question is unanswered. The first grader was an LLM whose call returned two things: a verdict per chunk (`SUFFICIENT`, `AMBIGUOUS`, `INSUFFICIENT`) and a
coverage per question (`COVERED`, `PARTIAL`, `NOT_COVERED`).

Which questions go on that list is where I got it wrong. The first pass already produced search variants, so I reused them as the checklist. It looked
like a free win, and it was a mistake: a variant is written to search better, not to say what the user wants. One that drifted ("health check policies" for a question
about readiness probes) could lower the confidence of a correct answer, or trigger a retry nobody needed.

Then the grader split the question itself, in the same call. It worked better, and it was still late: the search had already been made with both halves in one sentence.

## Two questions in one

A question that asks for two things becomes one vector, halfway between them, and the reranker reads it whole
too: one half hides the other. On 111 such questions, both sections reached the model in 30.

Variants do not fix it, because they say the same in other words and keep both halves in the sentence. What works is giving each part its own search and its own
reranking. First I did it in the retry, for the parts the grader found missing. Now the question is split before searching, and each part runs the whole graph on its own:

```java
List<CragState> states = splitter.parts(query).stream().map(part -> invokeGraph(part, partK)).toList();
```

With the current embeddings, both sections are read without any retry in 80 of the 111, against 45 with a single search.

Splitting has a trap. Code can cut "what is X, and how many days does Y keep the logs?" at the "and", and on the joined test questions that looked perfect. Real people write
"what is X, and who uses it?", and the second piece means nothing alone. The first version cut by code and had a model check the pieces, but the code found nothing the model missed,
so it went: a small decision model says whether the question asks for several things, and only then does a chat model write the parts. If either is unavailable, the question is searched whole.

## A grader that returns a probability

The LLM grader wrote a JSON with its verdicts. A decision model answers closed questions with the probability of each option, and needs no output to parse.
The one that is asked now is whether the chunks answer the question, talk about something else, or have nothing to do with it. On 283 cases kept aside it asks for 4 needless
retries of 205 and misses 4 of the 78 that need one. The larger model of the same family does no better (4 and 3), so the small one stays. If it fails, the LLM grades as before.

Two details took longer than the graph itself:

- **A retry must not lose what was already good.** Until the last round the grader discards nothing for good, so a chunk misjudged once gets a second look.
- **A broken answer from the LLM grader counts as insufficient**, never as fine. An unparseable verdict costs one retry, and it does
  not undo what an earlier round had judged. The opposite default would hand unchecked evidence to the reader as checked. If the
  model cannot be reached at all, the search results go back marked as unjudged, with low confidence.

Each retry runs one rewritten query, searched in Spanish and in English, with a larger `k` and more
candidates for the reranker (10, then 20, then 25). Chunks already scored are not scored again. There are two retries at most, which keeps the
worst case bounded: in this kind of system the cost is in the loop.

## Give the section back, not the chunk

Small chunks match well and read badly. The common fix stores each chunk with its neighbours, and that was my first version. It
stored every text about three times, crossed section boundaries, and made the grader judge text that belonged to
the chunk next door.

Now a chunk stores only itself plus the size of its section, and once the evidence is good enough the `expand` node decides: a section of up to
8,000 characters, about 2,000 tokens, comes back whole, and a larger one as each hit with its neighbours. There used to be three sizes, and the
very large one got less context than the medium one, which made no sense. The decision needs no extra query, because the size travels with the chunk.

## Say how sure you are, and let the code say no

The final coverage becomes a confidence: `high`, `medium`, `low` or `none`. It travels with the evidence to the MCP client and the search chat shows it.
With `none`, the code answers that the documentation does not cover the question and no model writes anything. A prompt that asks the
model to abstain works until it does not. When there is something to write from, a small decision model compares the finished answer with the
passages the writer read, and lowers the confidence if it says something they do not or may not answer the question.

Confidence is not perfect either. On the hard question set all eleven unanswerable questions were refused, but two of those refusals
declared more confidence than they should.

## What it costs, and what it buys

On 30 questions written after the design was closed and run once:

| | Result |
|---|---|
| Right end to end | 27 of 30 |
| Right facts, when the documents have them | 13 of 14 |
| Says it does not know, when they do not | 15 of 16 |
| Model calls per question | 4.0 |
| Latency, median and 95th percentile | 7.8 s and 12.6 s |

The second retry is a good part of that bill. With a single one it drops from 3.2 to 2.5 calls per question over five question sets, but one answer that
exists stops being found, so I kept two.

Whether the answers are backed by their chunks is checked in the evaluation, not in the application: a judge model reads each one next to
its fragments, and code compares the figures. The judge needed an exam of its own. Of 42 answers with one word changed on purpose it caught
22, mostly missing negations, and a stricter question took it to 40. A person also labelled answers without seeing any verdict: on the 15
they were sure of, the judge with its first question and the code agreed with them on 14. It is a small sample, and more human labels on
real mistakes would say more.

The lesson I would keep is not about CRAG. Each step everybody recommends costs something on every question, and only measuring stage by stage
showed which ones paid for it. Run the same comparison on your own documents before copying mine.
