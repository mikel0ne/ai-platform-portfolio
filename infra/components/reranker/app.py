"""Scores passages against a question with a cross-encoder, one request at a time."""
import asyncio
import logging
import os
import time
from functools import lru_cache
from pathlib import Path

import numpy as np
import onnxruntime as ort
from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel
from tokenizers import Tokenizer, Truncation

MODEL = Path(os.environ.get("MODEL_DIR", "/model"))
MAX_TOKENS = 512
MAX_WAITING = int(os.environ.get("MAX_WAITING", "2"))

log = logging.getLogger("uvicorn.error")
definition = Tokenizer.from_file(MODEL / "tokenizer.json")
definition.padding = None
definition.truncation = Truncation(max_length=MAX_TOKENS)
tokenizer = definition.compile()
options = ort.SessionOptions()
options.intra_op_num_threads = int(os.environ.get("THREADS", "0"))
session = ort.InferenceSession(str(MODEL / "model.onnx"), options, providers=["CPUExecutionProvider"])


# The corrective loop of a search asks again with the same question and mostly the same passages.
@lru_cache(maxsize=4096)
def score(query: str, document: str) -> float:
    ids = np.array([tokenizer.encode((query, document)).ids], dtype=np.int64)
    return float(session.run(None, {"input_ids": ids, "attention_mask": np.ones_like(ids)})[0][0, 0])


score("ready?", "ready")
app = FastAPI()
turn = asyncio.Lock()
pending = 0


class Question(BaseModel):
    query: str
    documents: list[str]


@app.get("/ready")
async def ready():
    return {"status": "ok"}


# Parallel requests would fight for the same cores and all of them would time out: they queue, and past the limit they are refused.
@app.post("/rerank")
async def rerank(asked: Question, request: Request):
    global pending
    if pending > MAX_WAITING:
        raise HTTPException(503, "too many requests waiting")
    pending += 1
    try:
        async with turn:
            start, known = time.perf_counter(), score.cache_info().hits
            scores = []
            for document in asked.documents:
                if await request.is_disconnected():
                    log.info("client gone after %d of %d passages", len(scores), len(asked.documents))
                    raise HTTPException(499, "client gone")
                scores.append(await asyncio.to_thread(score, asked.query, document))
            log.info("%d passages (%d already scored) in %.0f ms", len(scores), score.cache_info().hits - known, (time.perf_counter() - start) * 1000)
            return {"scores": scores}
    finally:
        pending -= 1
