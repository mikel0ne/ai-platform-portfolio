# 06 — Abstracción de embeddings y LLM interno

Decisión marco (ADR-003): el código de AutoOps **no sabe qué proveedor** calcula los embeddings ni ejecuta el
LLM interno. La implementación por defecto es **Gemini (Google AI Studio, capa gratuita)**.

## 1. Dónde usa AutoOps un modelo (y dónde no)

AutoOps es un servidor MCP: **el razonamiento de cara al usuario lo hace el cliente** (Claude Code/Copilot).
El servidor solo usa modelos en puntos **internos**:

| Uso | Interfaz LangChain4j | Por qué |
|---|---|---|
| **Embeddings al indexar** (ingesta) | `EmbeddingModel` (`@Primary`) | Calcular el vector del núcleo de cada chunk antes de insertarlo en Weaviate. |
| **Embeddings al consultar** (retrieve) | `EmbeddingModel` (`@Qualifier("queryEmbeddingModel")`) | Calcular el vector de la consulta del usuario. |
| **LLM interno** del bucle CRAG (`grade`, `rewrite`) | `ChatModel` | Reformular la consulta cuando la recuperación es floja, y calificar los fragmentos si el modelo de decisión no contesta. |
| **LLM interno** de la redacción del chat | `ChatModel` | Redactar la respuesta del front de búsqueda (no la tool MCP). |
| **Modelos de decisión** (reordenar, separar preguntas, calificar y juzgar la respuesta) | ninguna: `GeminiDecisionClient`, por HTTP | `gemini-decision-2` ordena los fragmentos (ADR-015); `gemini-decision-1` detecta las preguntas dobles, dice si los fragmentos contestan (ADR-020) y mira si la respuesta del chat sale de ellos y contesta a la pregunta, y en eso `gemini-decision-2` resuelve sus dudas (ADR-018). |

Indexar y consultar usan **dos beans distintos del mismo modelo**: cambian los reintentos y el `taskType`, que se manda a otros
modelos de Google pero no a `gemini-embedding-2`, que no lo admite. Este lee la tarea en el propio texto, y se lo pone `EmbeddingInput`: la pregunta va como
`task: search result | query: …` y el fragmento como `title: <ruta de encabezados> | text: …` (`none` si no hay título). El texto guardado y la
búsqueda por palabras no cambian. Medidas en el [ADR-016](../adr.md).

La tool MCP `search_docs` **no redacta**: devuelve chunks. Por eso el LLM del servidor es pequeño y de uso
acotado; no es el cerebro del producto.

La regla del proyecto: **ninguna clase fuera de `io.github.mikel0ne.autoops.llm.provider` importa clases de un proveedor
concreto.**

| Interfaz (la que ven RAG y chat) | Implementación Gemini (solo en `llm/provider`) |
|---|---|
| `dev.langchain4j.model.embedding.EmbeddingModel` | `GoogleAiEmbeddingModel` (`gemini-embedding-2`) |
| `dev.langchain4j.model.chat.ChatModel` | `GoogleAiGeminiChatModel` (`gemini-3.1-flash-lite` en local, `gemini-3.5-flash-lite` en el clúster) |

La traducción de la pregunta antes de la primera búsqueda usa un segundo `ChatModel`, envuelto en `TranslationModel`, con su propio
modelo (`autoops.translation.model`, siempre Gemini, sin reintentos ni respaldo; ADR-019). Escribir las partes de una pregunta doble usa otro igual, `SplitModel`
(`autoops.question-parts.split-model`, ADR-020).

> El modelo de embeddings real es **`gemini-embedding-2`**, no `text-embedding-004`: este último **no está
> disponible en el free tier** de Google AI Studio (lección de despliegue real, ver guía de infraestructura
> `03-weaviate.md`). La dimensión del vector la fija el modelo configurado, no un valor fijo en el código.

## 2. Configuración tipada

```java
package io.github.mikel0ne.autoops.config;

@Validated
@ConfigurationProperties("autoops.llm")
public record LlmProperties(
        @NotBlank String provider,            // gemini | (futuros: azure-openai, ollama...)
        @NotBlank String chatModelName,
        @NotBlank String embeddingModelName,
        @DurationUnit(ChronoUnit.SECONDS) Duration timeout,
        Integer maxRetries,
        Double temperature
) {}
```

`application.yml`:

```yaml
autoops:
  llm:
    provider: gemini
    api-key: ${GEMINI_API_KEY:}                # el valor llega del entorno; el código solo lee la propiedad
    chat-model-name: gemini-3.1-flash-lite     # uso interno; el clúster usa gemini-3.5-flash-lite
    embedding-model-name: gemini-embedding-2 # free tier real (text-embedding-004 no está disponible)
    timeout: 30s
    max-retries: 2
    temperature: 0.2                            # bajo: reformular/redactar, no creatividad
```

El YAML declara la propiedad `autoops.llm.api-key` sin valor real: por defecto se resuelve desde la variable de entorno `GEMINI_API_KEY` (en K8s, desde el Secret `autoops-llm-secret`), pero puede sobrescribirse como cualquier otra propiedad. El código solo lee `LlmProperties.apiKey()`.

## 3. Implementación por proveedor: un `@Configuration` condicional

```java
package io.github.mikel0ne.autoops.llm.provider;

@Configuration
@ConditionalOnProperty(name = "autoops.llm.provider", havingValue = "gemini", matchIfMissing = true)
public class GeminiModelConfig {

    @Bean
    @Lazy      // la clave solo hace falta al usar el modelo, no al arrancar
    @Primary   // inyección sin cualificar (p. ej. en tests) recibe este
    public EmbeddingModel embeddingModel(LlmProperties props) {
        return GoogleAiEmbeddingModel.builder()
                .apiKey(props.apiKey())
                .modelName(props.embeddingModelName())
                .taskType(taskType(props, GoogleAiEmbeddingModel.TaskType.RETRIEVAL_DOCUMENT))   // null con gemini-embedding-2
                .timeout(props.timeout())
                .maxRetries(props.maxRetries())
                .build();
    }

    @Bean("queryEmbeddingModel")
    @Lazy
    public EmbeddingModel queryEmbeddingModel(LlmProperties props) {
        return GoogleAiEmbeddingModel.builder()
                .apiKey(props.apiKey())
                .modelName(props.embeddingModelName())
                .taskType(taskType(props, GoogleAiEmbeddingModel.TaskType.RETRIEVAL_QUERY))   // null con gemini-embedding-2
                .timeout(props.timeout())
                .maxRetries(props.maxRetries())
                .build();
    }

    @Bean
    @Lazy
    public ChatModel chatModel(LlmProperties props, /* caché, Langfuse… */) {
        ChatModel gemini = GoogleAiGeminiChatModel.builder()
                .apiKey(props.apiKey())
                .modelName(props.chatModelName())
                .temperature(props.temperature())
                .timeout(props.timeout())
                .maxRetries(0)   // reintenta RetryingChatModel (autoops.llm-retry)
                .listeners(List.of(new LangfuseChatModelListener(/* … */)))   // platform-commons
                .build();
        ChatModel model = new RetryingChatModel(gemini, new GoogleAiFailureClassifier(), retryProps.policy(), "internal");   // platform-commons
        // con cache.enabled=true (solo desarrollo) se envuelve en CachingChatModel (platform-commons)
        return cacheProps.isCacheEnabled() ? new CachingChatModel(model, cache) : model;
    }
}
```

**Chat por un endpoint compatible con OpenAI.** Con `autoops.llm.openai-compatible.base-url` y `api-key`
(`OPENAI_COMPATIBLE_BASE_URL`, `OPENAI_COMPATIBLE_API_KEY`) el `ChatModel` pasa a ese endpoint (NVIDIA, un vLLM
propio…) con el modelo de `chat-model-name`; los embeddings siguen en Gemini, porque el índice está hecho con ellos.

**Sin embeddings, búsqueda por palabras.** Los embeddings tienen su propia cuota diaria. Si calcular el vector de la
consulta falla, `WeaviateGateway` busca solo con BM25 (`alpha` 0) y marca el span con `keywordOnly`, en lugar de
responder 503.

**Modelo de respaldo.** Si `chat-model-name` se queda sin cuota o no está disponible, la misma petición va a
`autoops.llm-fallback.model` (por defecto `gemini-3.1-flash-lite`), con los reintentos de `llm-retry`; con un
cortacircuitos, como en L1 (`FallbackChatModel`, en `platform-commons`). Si el principal ya es ese modelo, como en
local, no hay respaldo.

**Sin modelo de decisión.** Si `gemini-decision-1` falla o no tiene cuota, los fragmentos los califica el modelo de chat. El juez de la respuesta
empieza por `gemini-decision-1` y solo consulta `gemini-decision-2` si el primero duda o falla; si fallan los dos, la confianza no cambia. Sin el que detecta
las preguntas dobles, o sin el que escribe sus partes, la pregunta se busca entera.

**Sin modelo de chat.** Si tampoco contesta este, `search_docs` devuelve lo que encontró con confianza
`low`, o lo que aprobó la vuelta anterior. `/search`, si no hay veredicto que conservar o no contesta el redactor, avisa de
que el servicio no está disponible, sin fuentes; nunca dice que la documentación no lo cubre. Los errores que sí salen,
por HTTP o por MCP, llevan un mensaje propio (`PublicError`): nunca el del proveedor.

## 4. Añadir un proveedor nuevo (receta)

Ejemplo: Azure OpenAI. Total: 1 dependencia + 1 clase + configuración. Cero cambios en tools, RAG, CRAG o K8s.

1. **Dependencia** en `pom.xml`: `langchain4j-azure-open-ai`.
2. **Clase** `AzureOpenAiModelConfig` junto a la de Gemini, con `@ConditionalOnProperty(... havingValue =
   "azure-openai")`, definiendo los dos beans `EmbeddingModel` (indexar/`@Primary` y `queryEmbeddingModel`) y
   `ChatModel`. Si el proveedor no distingue `taskType` (no todos lo hacen), los dos beans son simplemente
   idénticos — la abstracción no obliga a la asimetría, solo la deja disponible cuando el proveedor la soporta.
3. **Configuración** (despliegue): `AUTOOPS_LLM_PROVIDER=azure-openai`, claves en el Secret y model names en el
   YAML.
4. **Atención a los embeddings**: si el modelo nuevo lee la tarea en el texto, su formato va en `EmbeddingInput`, y si cambia el formato hay que volver a ingestar. Si el modelo de embeddings cambia de dimensión (la de `gemini-embedding-2`
   no es la misma que la de `text-embedding-3-small`, p. ej.), hay que **recrear la clase `AutoopsDocChunk` de
   Weaviate** con la nueva dimensión y **re-ingestar** el corpus. El LLM interno, en cambio, es intercambiable
   sin migración.

## 5. El proveedor falso para tests

La misma mecánica da el "proveedor de tests": un `EmbeddingModel`/`ChatModel` stub, construido a mano (sin
`@Configuration` condicional). Permite probar el bucle CRAG programando respuestas fijas del calificador y
del reformulador, sin tocar Gemini ni la red.

```java
class ScriptedChatModel implements ChatModel {
    private final Deque<String> responses;
    ScriptedChatModel(String... responses) { this.responses = new ArrayDeque<>(List.of(responses)); }
    @Override public ChatResponse chat(ChatRequest request) {
        return ChatResponse.builder().aiMessage(AiMessage.from(responses.poll())).build();
    }
}
```

## 6. Reglas de oro

1. Ningún `import dev.langchain4j.model.googleai.*` (ni de otro vendor) fuera de `llm/provider`.
2. Modelo, temperatura y timeout se leen siempre de `LlmProperties` — nunca hardcodeados.
3. Toda llamada al LLM lleva timeout.
4. Los logs nunca incluyen la API key ni payloads completos en niveles ≥ INFO.
5. La cuota gratuita de Gemini se respeta con: modelo `flash-lite`, temperatura baja y el uso **acotado** del
   LLM (solo `grade` y `rewrite` del CRAG y la redacción del chat; la tool MCP no consume LLM del servidor).
