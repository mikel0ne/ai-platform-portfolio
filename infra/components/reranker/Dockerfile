FROM python:3.13-slim AS model
ARG REPO=https://huggingface.co/Horizon-Labs/multilingual-reranker-small/resolve/71cee4be46041e0d204350b57189e5903fe735e1
WORKDIR /model
ADD ${REPO}/onnx/model_quantized.onnx model.onnx
ADD ${REPO}/tokenizer.json tokenizer.json
COPY SHA256SUMS /
RUN sha256sum -c /SHA256SUMS && chmod 644 *

FROM python:3.13-slim
WORKDIR /app
COPY requirements.lock ./
RUN pip install --no-cache-dir -r requirements.lock
COPY --from=model /model /model
COPY app.py ./
# ONNX Runtime reports usage to Microsoft unless told not to.
ENV ORT_DISABLE_TELEMETRY=1
USER 65534
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8080", "--no-access-log"]
