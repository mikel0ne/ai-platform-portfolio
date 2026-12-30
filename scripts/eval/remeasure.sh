#!/usr/bin/env bash
# Measures what is deployed with the production model, in order of importance, until the daily quota runs out. Every step resumes
# where it stopped, so the same command the next day finishes the job. About 480 of the 500 requests a day of the free tier.
#   GEMINI_API_KEY in the environment; for the RAG, also: kubectl port-forward svc/weaviate 8088:8080 -n infra
#   bash scripts/eval/remeasure.sh [router|conversations|rag|judge ...]
#   bash scripts/eval/remeasure.sh answers   the final answer with and without the reranker (rag_answer_effect.py); about 370 requests
#   bash scripts/eval/remeasure.sh blind2    the second blind sets, measured once: another day, they do not fit in the same quota
# With the Langfuse keys in ENV_FILE (infra/.env.local of the main checkout) and Langfuse up, the calls are also recorded there;
# then measured_cost.py says what each one cost. LANGFUSE=off skips it.
set -uo pipefail
cd "$(dirname "$0")/../.."
MODEL=${MODEL:-gemini-3.5-flash-lite}
VARIANT=${VARIANT:-contract}
RAG_ARM=${RAG_ARM:-decision2}
: "${GEMINI_API_KEY:?missing}"
export COPILOT_LLMFALLBACK_ENABLED=false AUTOOPS_LLMFALLBACK_ENABLED=false
ENV_FILE=${ENV_FILE:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/infra/.env.local}
LANGFUSE_HOST=${LANGFUSE_HOST:-http://langfuse.local}
SINCE=$(date -u +%Y-%m-%dT%H:%M:%SZ)

key() { # value of a variable, from the environment or ENV_FILE
  printenv "$1" || sed -n "s/^$1=//p" "$ENV_FILE" 2>/dev/null | tail -n 1 | tr -d "\r\"'"
}

langfuse=false
if [ "${LANGFUSE:-on}" != off ] && [ -n "$(key LANGFUSE_L1COPILOT_SECRET_KEY)" ] && [ -n "$(key LANGFUSE_AUTOOPS_SECRET_KEY)" ] \
  && curl -fsS -m 5 -o /dev/null "$LANGFUSE_HOST/api/public/health"; then
  langfuse=true
fi
echo "Langfuse: $langfuse"
steps=("$@")
[ ${#steps[@]} -eq 0 ] && steps=(router conversations rag judge)

maven() { # module, test
  local module=$1 test=$2 app=AUTOOPS prefix=AUTOOPS
  [ "$module" = l1-copilot/backend ] && app=L1COPILOT prefix=COPILOT
  LANGFUSE_PUBLIC_KEY=$(key "LANGFUSE_${app}_PUBLIC_KEY") LANGFUSE_SECRET_KEY=$(key "LANGFUSE_${app}_SECRET_KEY") \
    env "${prefix}_LANGFUSE_ENABLED=$langfuse" "${prefix}_LANGFUSE_ENDPOINT=$LANGFUSE_HOST/api/public/otel" "${prefix}_LANGFUSE_ENVIRONMENT=conversation-eval" \
    ./autoops/backend/mvnw -q -f pom.xml -pl "$module" -am -Dsurefire.failIfNoSpecifiedTests=false test -Dtest="$test"
}

router() { # cases file, variant, set of router_result.py
  ROUTER_EVAL=true ROUTER_EVAL_CASES=$1 ROUTER_EVAL_VARIANT=$2 ROUTER_EVAL_PAUSE_MS=4500 ROUTER_EVAL_MIN=0 ROUTER_EVAL_MIN_SECURITY=0 \
    LANGCHAIN4J_GEMINI_MODEL_NAME=$MODEL maven l1-copilot/backend RouterEvalTest | grep -A8 '^Totals'
  python3 scripts/eval/router_result.py "l1-copilot/backend/target/router-eval-cache-$MODEL-$2.json" --model "$MODEL" --set "$3"
}

rag() { # sets
  local set
  curl -fsS -m 5 -o /dev/null http://127.0.0.1:8088/v1/.well-known/ready \
    || { echo "rag not measured: a port-forward is missing (see the top of this script)" >&2; return 1; }
  for set in $1; do
    RAG_EVAL=true RAG_EVAL_ARM=$RAG_ARM RAG_EVAL_SET=$set AUTOOPS_LLM_CHAT_MODEL_NAME=$MODEL AUTOOPS_WEAVIATE_CLASS_NAME=RagEvalTitled \
      AUTOOPS_CRAG_RETRIEVALPARALLELISM=1 RAG_EVAL_MIN_HIT=0 RAG_EVAL_MIN_ABSTENTION=0 RAG_EVAL_MIN_SECURITY=0 maven autoops/backend RagEvalTest | grep -A40 '^Hybrid' || break
  done
}

rag_answers() { # arm, how many candidates the reranker reads
  RAG_EVAL=true RAG_EVAL_ARM=$1 RAG_EVAL_SET=synthetic RAG_RESULT_PREFIX=answers- RAG_EVAL_QUERIES="$(cygpath -m "$PWD" 2>/dev/null || pwd)/scripts/eval/out/rag/answer-queries.json" \
    AUTOOPS_CRAG_RERANKCANDIDATES=$2 AUTOOPS_LLM_CHAT_MODEL_NAME=$MODEL AUTOOPS_WEAVIATE_CLASS_NAME=RagEvalTitled AUTOOPS_CRAG_RETRIEVALPARALLELISM=1 \
    RAG_EVAL_MIN_HIT=0 RAG_EVAL_MIN_ABSTENTION=0 RAG_EVAL_MIN_SECURITY=0 maven autoops/backend RagEvalTest > scripts/eval/out/rag/answers.log 2>&1 \
    && ! grep -q 'not measured, out of quota' scripts/eval/out/rag/answers.log
}

answers() { # both versions advance together, so a run cut short leaves complete pairs
  local count
  for count in 12 24 36 48 60 72; do
    python3 scripts/eval/rag_answer_effect.py --queries "$count"
    rag_answers "$RAG_ARM" 10 && rag_answers "no-reranker-$RAG_ARM" 0 || { echo "stopped at the first $count questions: run it again to resume" >&2; return 1; }
    echo "$count questions with both versions"
  done
  RAG_ANSWER_ARM=$RAG_ARM python3 scripts/eval/rag_answer_effect.py --judge --env-file "$ENV_FILE" && RAG_ANSWER_ARM=$RAG_ARM python3 scripts/eval/rag_answer_effect.py
}

judge() { # sets. The report takes the support and the relevance from gemini-decision-2; clef-2 is the second opinion (Cloudflare, free up to 10,000 neurons a day)
  local set model
  for set in $1; do
    [ -f "scripts/eval/results/rag-$RAG_ARM-$set.json" ] || continue
    python3 scripts/eval/rag_judge_eval.py --arm "$RAG_ARM" --set "$set" --judge gemini-decision-2 --relevance
    for model in gemini-decision-2 clef-2; do
      python3 scripts/eval/rag_judge_eval.py --arm "$RAG_ARM" --set "$set" --judge "$model"
    done
  done
}

for step in "${steps[@]}"; do
  echo "== $step"
  case $step in
    router)
      router golden-router-cases.json "$VARIANT" golden && router router-blind-cases.json "$VARIANT-blind" blind ;;
    conversations)
      CONVERSATION_EVAL=true CONVERSATION_EVAL_PAUSE_MS=4000 LANGCHAIN4J_GEMINI_MODEL_NAME=$MODEL \
        CONVERSATION_EVAL_OUT="$PWD/scripts/eval/results/conversations-$MODEL.json" maven l1-copilot/backend ConversationEvalTest > /dev/null ;;
    rag) rag "${RAG_SETS:-parts review hard blind}" ;;
    blind2)
      [ -f "scripts/eval/results/router-java-blind2-$MODEL.json" ] || router router-blind-cases-v2.json "$VARIANT-blind2" blind2
      rag blind2; judge blind2 ;;
    answers) answers ;;
    judge) judge "${RAG_SETS:-parts review hard blind}" ;;
    *) echo "unknown step: $step" >&2; exit 2 ;;
  esac
done
[ "$langfuse" = true ] && python3 scripts/eval/measured_cost.py --since "$SINCE" --host "$LANGFUSE_HOST" --env-file "$ENV_FILE"
python3 scripts/eval/eval_report.py --gate
