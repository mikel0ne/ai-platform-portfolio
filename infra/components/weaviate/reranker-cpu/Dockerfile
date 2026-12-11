FROM alpine:3.20 AS src
ARG REF=200383773a04411a52c0bd626e51b4072b076a8f
ADD https://codeload.github.com/weaviate/reranker-transformers/tar.gz/${REF} /src.tar.gz
RUN mkdir /code && tar -xzf /src.tar.gz -C /code --strip-components=1

FROM python:3.11-slim
ARG MODEL_NAME=cross-encoder/ms-marco-MiniLM-L-6-v2
WORKDIR /app
COPY --from=src /code/app.py /code/crossencoder.py /code/download.py /code/meta.py ./
# Upstream requirements.txt pins CUDA torch; install the CPU wheel instead and keep the other pins in sync with it.
COPY requirements.lock ./
RUN pip install --no-cache-dir --extra-index-url https://download.pytorch.org/whl/cpu -r requirements.lock
RUN MODEL_NAME=${MODEL_NAME} ./download.py
ENTRYPOINT ["/bin/sh","-c"]
CMD ["uvicorn app:app --host 0.0.0.0 --port 8080"]
