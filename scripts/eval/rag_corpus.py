#!/usr/bin/env python3
"""Freezes the documentation the RAG evaluation indexes, so every arm searches the same corpus.

Copies the Markdown of one commit to out/rag/corpus and, when a Weaviate class already holds the same chunks, reuses
their vectors instead of spending embedding quota (reads only). The documents under docs/ and scripts/ stay out: they quote
the golden questions. Only reuse a class ingested with the text EmbeddingInput.java embeds today: vectors of an earlier format are refused when the
cache already has one of the same chunks to compare with.

  python scripts/eval/rag_corpus.py --ref main
  python scripts/eval/rag_corpus.py --ref main --reuse AutoopsDocChunk    # needs the port-forward of Weaviate on 8088
"""
import argparse
import hashlib
import json
import math
import shutil
import struct
import subprocess
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE / "out" / "rag"
ROOTS = ("autoops/", "l1-copilot/", "infra/")


def git(*args):
    return subprocess.run(["git", *args], cwd=HERE.parents[1], capture_output=True, check=True).stdout


def indexed(path):
    return path.endswith(".md") and (path == "README.md" or path.startswith(ROOTS))


def snapshot(ref):
    commit = git("rev-parse", "--short", ref).decode().strip()
    corpus = OUT / "corpus"
    if corpus.exists():
        shutil.rmtree(corpus)
    paths = [p for p in git("ls-tree", "-r", "--name-only", ref).decode().splitlines() if indexed(p)]
    for path in paths:
        target = corpus / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(git("show", f"{ref}:{path}").replace(b"\r\n", b"\n"))
    (OUT / "commit.txt").write_text(commit, encoding="utf-8")
    return commit, len(paths)


def embedded(row, model):
    """The text EmbeddingInput.java embeds for a chunk."""
    if model != "gemini-embedding-2":
        return row["text"]
    title, section = row["title"] or "", row["section"] or ""
    path = section if section.startswith(title) else f"{title} > {section}" if section.strip() else title
    return f"title: {path if path.strip() else 'none'} | text: {row['text']}"


def cosine(a, b):
    return sum(x * y for x, y in zip(a, b)) / (math.hypot(*a) * math.hypot(*b))


def reuse_vectors(url, class_name, model):
    """Same key as EvalModels.java, so the Java side finds them as if it had embedded the text itself."""
    query = "{Get{%s(limit:5000){text title section _additional{vector}}}}" % class_name
    request = urllib.request.Request(f"{url}/v1/graphql", json.dumps({"query": query}).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=120) as response:
        rows = json.load(response)["data"]["Get"][class_name]
    folder = OUT / "cache" / "embeddings"
    folder.mkdir(parents=True, exist_ok=True)
    files = {folder / f"{hashlib.sha256(f'{model}|doc|{embedded(row, model)}'.encode()).hexdigest()}.f32": row["_additional"]["vector"] for row in rows}
    known = {file: vector for file, vector in files.items() if file.is_file()}
    if any(cosine(vector, struct.unpack(f"<{file.stat().st_size // 4}f", file.read_bytes())) < .99 for file, vector in known.items()):
        raise SystemExit(f"{class_name} holds vectors of another embedding format: ingest it again before reusing them")
    for file, vector in files.items():
        if file not in known:
            file.write_bytes(struct.pack(f"<{len(vector)}f", *vector))
    return len(files)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--ref", default="HEAD")
    parser.add_argument("--reuse", metavar="CLASS", help="Weaviate class whose vectors can be reused")
    parser.add_argument("--weaviate", default="http://localhost:8088")
    parser.add_argument("--embedding-model", default="gemini-embedding-2")
    args = parser.parse_args()
    print("commit %s, %d documents" % snapshot(args.ref))
    if args.reuse:
        print(f"{reuse_vectors(args.weaviate, args.reuse, args.embedding_model)} vectors available for reuse")


if __name__ == "__main__":
    main()
