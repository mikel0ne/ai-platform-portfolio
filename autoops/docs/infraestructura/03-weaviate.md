# 03 — Weaviate (base vectorial del RAG)

AutoOps usa **Weaviate** como almacén de embeddings y motor de búsqueda del RAG. Se elige sobre pgvector porque
ofrece **búsqueda híbrida (BM25 + vector)** en una sola consulta (ver `docs/arquitectura/02` ADR-005). Los **embeddings los calcula AutoOps** (LangChain4j con Gemini),
así que Weaviate corre **sin módulo vectorizador** (`vectorizer: none`).

## 1. Weaviate es COMPARTIDO (namespace `infra`)

Igual que el Postgres del portfolio, hay **una sola instancia de Weaviate** para todos los proyectos, en el
namespace `infra`. Cada proyecto crea **su propia clase** (AutoOps → `AutoopsDocChunk`); no se comparte el
índice. El manifiesto y el script viven en la plataforma compartida, no en este proyecto:

- Manifiesto: `infra/components/weaviate/weaviate.yaml` (StatefulSet + Service + PVC, sin módulos).
- Reranker: `infra/components/reranker/reranker.yaml` (cross-encoder Horizon small, §3).
- Script idempotente: `infra/scripts/06-setup-weaviate.sh` (despliega ambos y espera a Ready).

```bash
bash infra/scripts/06-setup-weaviate.sh
```

DNS interno: `weaviate.infra.svc.cluster.local` (HTTP `8080`, gRPC `50051`). Sin auth (local).

## 2. La clase `AutoopsDocChunk`

El esquema lo crea **AutoOps al primer uso** (`WeaviateGateway.ensureSchema`, idempotente), no se gestiona a
mano. Forma lógica:

```jsonc
{
  "class": "AutoopsDocChunk",
  "vectorizer": "none",
  "properties": [
    { "name": "text",    "dataType": ["text"] },
    { "name": "title",   "dataType": ["text"] },
    { "name": "source",  "dataType": ["text"], "tokenization": "field" },
    { "name": "section", "dataType": ["text"] },
    { "name": "url",     "dataType": ["text"], "tokenization": "field" },
    { "name": "origin",  "dataType": ["text"], "tokenization": "field" },
    { "name": "docId",   "dataType": ["text"], "tokenization": "field" },
    { "name": "hash",    "dataType": ["text"], "tokenization": "field" },
    { "name": "order",   "dataType": ["int"] },
    { "name": "sectionChars", "dataType": ["int"] }
  ]
}
```

> **Esquema completo en doc de arquitectura `05-contratos-api-datos.md` §4** (contrato canónico). Importante:
> `ensureSchema()` es **idempotente** — si la clase ya existe en el clúster con un esquema más viejo (p. ej. sin
> `title`/`url`/`origin`/`docId`/`hash`/`sectionChars`), NO la migra sola. Tras cualquier cambio de esquema hace falta
> `bash infra/scripts/ingest-autoops.sh --reset` (borra y recrea la clase + reingesta) para que coincida con el
> código real.

La **dimensión del vector** la fija el primer embedding insertado (no está prefijada porque `vectorizer: none`).
El modelo es **Gemini `gemini-embedding-2`** (el free tier real; `text-embedding-004` **no** está disponible
en esta API/key). Si se cambia de modelo, recrear la clase y **re-ingestar** (`ingest-autoops.sh --reset`).
Si solo cambia el texto que se embebe (ADR-016), basta `ingest-autoops.sh`, sin vaciar: cada ingesta calcula otra vez todos los vectores.

## 3. Reranking

Weaviate busca y **otro ordena**: `gemini-decision-2` y, de respaldo, el servicio `reranker` (ns `infra`), con el modelo Horizon small
([`Horizon-Labs/multilingual-reranker-small`](https://huggingface.co/Horizon-Labs/multilingual-reranker-small), Apache-2.0, entrenado
en más de 40 idiomas, español incluido) sobre ONNX Runtime y solo CPU. Revisión del modelo, dependencias y sumas de los ficheros
están fijadas en `infra/components/reranker/`.

- `POST /rerank {query, documents}` devuelve `{scores}`. Atiende **una petición cada vez** con 4 hilos: varias a la vez se repartirían
  los mismos núcleos y todas llegarían tarde. Deja dos en espera (`MAX_WAITING`) y a las demás les contesta 503 al momento.
- Ordenar 10 fragmentos en el portátil: p50 2,6 s y p95 3,8 s; ocupa unos 650 MB de RAM. Los pares ya puntuados se recuerdan, así que otra vuelta del
  bucle correctivo solo paga los fragmentos nuevos.
- Solo ordena cuando `gemini-decision-2` no contesta (429, más de 3 s, error) o no hay `GEMINI_API_KEY`. Si Horizon está caído, falla, tiene
  la cola llena o tarda más de 15 s (`autoops.reranker.timeout`), queda el orden de la búsqueda. El log del backend dice quién ordenó
  (`GeminiDecisionReranker ordered 10 chunks in ...`).
- En local: `kubectl port-forward svc/reranker 8091:8080 -n infra`.

```powershell
infra\components\reranker\build.ps1 -Tag <semver> -Push   # construir y subir la imagen
wsl -d rancher-desktop -e env TAG=<semver> sh /mnt/c/<repo>/infra/components/reranker/test.sh   # puntuaciones y cola
```

GitHub Actions construye la imagen y pasa la misma prueba cuando cambia el componente (`.github/workflows/reranker.yml`).

Las cifras de calidad están en [`03-tools-mcp.md`](../arquitectura/03-tools-mcp.md). Las clases creadas antes conservan
`moduleConfig: reranker-transformers`, que Weaviate ignora sin ese módulo.

## 4. Conexión desde AutoOps

El backend recibe la conexión por el ConfigMap del chart (`infra/values-autoops-backend.yaml`):

```
AUTOOPS_WEAVIATE_HOST=weaviate.infra.svc.cluster.local
AUTOOPS_WEAVIATE_PORT=8080
AUTOOPS_WEAVIATE_CLASS_NAME=AutoopsDocChunk
AUTOOPS_RERANKER_URL=http://reranker.infra.svc.cluster.local:8080
```

## 5. Acceso local (debug) y reset

```bash
# Inspeccionar esquema/objetos desde el host
kubectl port-forward svc/weaviate 8088:8080 -n infra
# http://localhost:8088/v1/schema   ·   http://localhost:8088/v1/objects?class=AutoopsDocChunk

# Reset del índice de AutoOps (re-ingesta con embeddings nuevos)
bash infra/scripts/ingest-autoops.sh --reset
```

La **ingesta del corpus** (poblar `AutoopsDocChunk`) se ejecuta tras desplegar la app: ver guía
[07-operacion-troubleshooting.md](07-operacion-troubleshooting.md) §3.

Continuar con [04-dockerizacion.md](04-dockerizacion.md).
