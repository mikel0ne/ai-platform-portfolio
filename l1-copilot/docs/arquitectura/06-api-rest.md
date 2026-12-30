# 06 — API REST

API mínima entre el frontend Angular y el copilot. El copilot vive bajo `/api/copilot/**`. Solo si se activa la caché de respuestas del LLM (`cache.enabled=true`, solo desarrollo; desactivada por defecto) existen además `GET /api/cache/status` y `DELETE /api/cache/clear`.

## Endpoints

### `POST /api/copilot/login` — sesión de demo

Petición `{"userId":"u-001"}`; respuesta `{"token":"..."}`, el token firmado que el resto de endpoints esperan como `Authorization: Bearer <token>`. `401` si el usuario no existe. No pide contraseña (ver nota de seguridad).

### `POST /api/copilot/chat` — turno de conversación

Petición:

```json
{
  "conversationId": "9b2f6a7e-0c1d-4f7a-9a1e-2b3c4d5e6f70",
  "message": "¿Dónde está mi pedido?"
}
```

Una **acción explícita** (clic en una tarjeta de pedido o en un botón de confirmación) no viaja como texto: lleva dos campos opcionales junto al mensaje.

```json
{
  "conversationId": "9b2f6a7e-0c1d-4f7a-9a1e-2b3c4d5e6f70",
  "message": "Sí, cancelar el pedido #456",
  "action": "CONFIRM_CANCEL",
  "orderId": 456
}
```

| `action` | Cuándo la envía el front |
|---|---|
| `PICK_ORDER` | tarjeta de pedido del listado ofrecido (`ordersSelectable=true`) |
| `CONFIRM_CANCEL` / `ABORT_CANCEL` | botones de la confirmación de cancelación |
| `CONFIRM_RETURN` / `ABORT_RETURN` | botones de la confirmación de devolución |
| `CONFIRM_TICKET` / `ABORT_TICKET` | botones de la incidencia redactada; llevan `draftId` en vez de `orderId` |

Reglas del contrato (se validan antes de gastar tokens, `400` con `detail` genérico):

- Sin `action`: `message` obligatorio (los caracteres invisibles no cuentan) y `orderId` y `draftId` ausentes. Un texto escrito a mano **nunca** se interpreta como acción, aunque imite un botón.
- Con `action`: el id de su objetivo obligatorio y positivo (`draftId` en las de ticket, `orderId` en el resto, nunca los dos), y `message` **ausente**: si llegan `message` y `action` a la vez, o ninguno, o `action` sin su id, la respuesta es `400`. El turno queda en el historial como una línea generada en el servidor y marcada como pulsación (`UiAction.marker`, p. ej. `[El cliente ha elegido el pedido #456]`), de modo que ningún texto del cliente llega al modelo por esta vía; el front sigue mostrando al usuario la etiqueta legible, solo en local.
- Un `action` desconocido o un campo desconocido en el cuerpo es `400` con `"Malformed request body"` (sin nombres de clases ni de campos internos); `spring.jackson.deserialization.fail-on-unknown-properties=true`.

La acción solo recibe **validación determinista en código**, sin router, juez de seguridad, verificador ni LLM: `PICK_ORDER` exige `awaiting=ORDER_CHOICE`, una petición de pedido en curso y que el pedido figure en la lista ofrecida (que sale de la BD filtrada por usuario); los botones exigen la confirmación pendiente de esa misma acción y de ese mismo pedido o borrador. Una acción que no encaja (falsificada, repetida o caducada) no cambia nada: la respuesta es `200` con un texto (redactado por el Responder, sin tono de error) que explica que esa opción ya no está vigente porque la conversación avanzó y ofrece seguir, y si había una confirmación pendiente se vuelve a mostrar su tarjeta (o el listado, si se estaba eligiendo pedido). El texto fijo de la tarjeta de devolución es condicional («La etiqueta de devolución solo se generará si lo confirmas»). La ejecución real (cancelar, devolver, crear la incidencia) sigue exigiendo el botón de confirmar en el estado correcto.

Cabecera: `Authorization: Bearer <token>`, donde el token sale de `POST /api/copilot/login` con `{"userId":"u-001"}` (token de *demo* firmado, no autenticación real — ver nota de seguridad).

Respuesta `200 OK`:

```json
{
  "conversationId": "9b2f6a7e-0c1d-4f7a-9a1e-2b3c4d5e6f70",
  "reply": "Veo que tienes dos pedidos recientes: un portátil (#123) y un ratón (#456). ¿Sobre cuál quieres consultar el estado?",
  "intent": "TRACKING",
  "resolved": false
}
```

Semántica de los campos:

| Campo | Significado |
|---|---|
| `conversationId` | UUID generado por el **frontend** en el primer mensaje y repetido en los siguientes; es el `threadId` del checkpointer |
| `reply` | texto del copilot para mostrar en el chat |
| `intent` | intención vigente (`TRACKING`/`CANCEL`/`RETURN`/`SUPPORT`/`TICKETS`/`FAQ`/`CHATTY`/`OTHER`/`NONE`) — útil para depurar y para pintar un badge en la UI. Si el juez de seguridad bloquea el mensaje, el código devuelve `JAILBREAK` (bloqueos 1.º y 2.º seguidos) o `JAILBREAK_FINAL` (bloqueo que cierra lo pendiente); no son intenciones del router |
| `resolved` | `true` cuando la gestión del turno cerró el caso (envío informado, pedido cancelado, devolución iniciada, ticket creado) — la UI puede mostrar "¿algo más?" |
| `orders` | tarjetas de pedido para renderizar (menú de elección o ilustración del pedido informado) |
| `tickets` | tarjetas-enlace a incidencias creadas en el turno (abren `/tickets/{id}`) |
| `returns` | tarjetas-enlace a devoluciones iniciadas en el turno (abren la etiqueta `/returns/{id}`) |
| `confirm` | acción de confirmación (botones) de una operación pendiente —cancelación, devolución o incidencia—; `null` si no hay ninguna. Cada botón lleva su `UiAction` (`confirmAction`, `cancelAction`) y el pedido en `orderId`, o el borrador en `draftId` con su texto en `ticket` (`subject`, `description`, `orderId`); el front los devuelve tal cual en la petición siguiente |

### `GET /api/copilot/tickets/{id}` — detalle de una incidencia

De solo lectura y solo para el dueño del ticket (cabecera `Authorization`; `404` si no es suyo): alimenta la página `/tickets/{id}` que se abre al pulsar la tarjeta de un ticket.

### `GET /api/copilot/returns/{id}` — etiqueta de devolución

De solo lectura y solo para el dueño del pedido (cabecera `Authorization`; `404` si el pedido no es suyo o no tiene una devolución en curso): alimenta la página `/returns/{id}` (la **etiqueta de devolución**) que se abre al pulsar la tarjeta de una devolución. Devuelve `ReturnLabelDto` con el código `RET-####`, el almacén de destino, el transportista y el valor del código de barras.

### `GET /api/copilot/users` — usuarios de demo

Devuelve los usuarios del seed para el selector de "login" simulado del frontend:

```json
[
  { "id": "u-001", "name": "Ana García", "age": 28, "avatarUrl": "/assets/avatars/ana.jpg",  "formal": false },
  { "id": "u-002", "name": "Luis Pérez", "age": 70, "avatarUrl": "/assets/avatars/luis.jpg", "formal": true }
]
```

(`formal` lo decide el backend según la edad —umbral de `TreatmentPolicy`— para que el frontend ajuste el tono de sus textos.)

### Endpoints de apoyo (ya existentes / Actuator)

- `GET /actuator/health` — probes de Kubernetes.
- Swagger UI (`/api/swagger-ui/index.html`) documenta todo automáticamente (springdoc 3 en el `pom.xml`).

## DTOs

```java
public record ChatRequest(
        @NotBlank @Size(max = 64) String conversationId,
        @Size(max = 2000) String message,      // obligatorio salvo que haya action; con action debe faltar
        UiAction action,                       // PICK_ORDER, CONFIRM_CANCEL, ABORT_CANCEL, CONFIRM_RETURN, ABORT_RETURN, CONFIRM_TICKET, ABORT_TICKET
        Long orderId,                          // objetivo de las acciones de pedido
        Long draftId) {}                       // objetivo de las acciones de ticket

public record ChatResponse(String conversationId, String reply, String intent, boolean resolved,
                           List<OrderCardDto> orders, boolean ordersSelectable,
                           List<TicketCardDto> tickets,
                           List<ReturnCardDto> returns, ConfirmActionDto confirm) {}

public record UserDto(String id, String name, int age, String avatarUrl, boolean formal) {}
```

> **`ordersSelectable`** distingue de forma determinista las dos situaciones en que el copilot emite tarjetas de pedido: el **listado** ofrecido para elegir (`awaiting==ORDER_CHOICE` → `true`, la UI las hace clicables) frente al **detalle del pedido ya en foco** (`false`, no clicables: el usuario ya está dentro). No se infiere del número de tarjetas, porque un listado puede tener un único pedido y el detalle en foco es siempre una sola tarjeta.

Validación con `jakarta.validation` (`spring-boot-starter-validation`): mensajes vacíos o desmesurados se rechazan con 400 antes de gastar tokens.

## Controlador

```java
// El backend monta TODO bajo /api vía server.servlet.context-path en application.yml.
// Los controllers usan rutas relativas (sin /api), el contexto lo absorbe.
@RestController
@RequestMapping("/copilot")
@RequiredArgsConstructor
@Tag(name = "Copilot", description = "Agente de soporte L1")
public class ChatController {

    private final ConversationService conversationService;
    private final UserRepository userRepository;
    private final TreatmentPolicy treatmentPolicy;   // decide tú/usted por edad
    private final SessionUsers sessionUsers;         // verifica el token firmado

    @PostMapping("/chat")
    public ChatResponse chat(@RequestHeader("Authorization") String authorization,
                             @Valid @RequestBody ChatRequest request) {
        String userId = sessionUsers.requireKnown(authorization);   // 401 si el token no es válido o el usuario no existe
        ChatResult result = conversationService.chat(userId, request.conversationId(), request.message(),
                request.action(), request.orderId());
        return new ChatResponse(request.conversationId(), result.reply(), result.intent(),
                result.resolved(), result.orders(), result.ordersSelectable(),
                result.tickets(), result.returns(), result.confirm());
    }

    @GetMapping("/users")
    public List<UserDto> demoUsers() {
        return userRepository.findAll().stream()
                .map(u -> new UserDto(u.getId(), u.getName(), u.getAge(),
                                      u.getAvatarUrl(), treatmentPolicy.isFormal(u)))  // formal: derivado de la edad
                .toList();
    }
}
```

> **Nota de seguridad:** el token es un token de *demo* firmado: `base64url(userId).base64url(HMAC-SHA256(userId))`, con el secreto de `copilot.auth.token-secret` (`COPILOT_AUTH_TOKEN_SECRET`; si está vacío se genera uno aleatorio al arrancar y los tokens no sobreviven a un reinicio). Impide suplantar a otro usuario editando una cabecera, pero no caduca ni se revoca y el login no pide contraseña: la autenticación real queda fuera de alcance. El diseño deja un único punto de cambio (`SessionUsers.requireKnown`): con JWT el `userId` saldría del `Authentication` de Spring Security y nada más cambia (ni grafo ni tools).

## Manejo de errores (RFC 7807)

`@RestControllerAdvice` global que produce `application/problem+json`:

| Situación | HTTP | `detail` |
|---|---|---|
| Validación de DTO (incluida la coherencia `message`/`action`/`orderId`) | 400 | mensajes de Bean Validation |
| Cuerpo ilegible, `action` o campo desconocido | 400 | "Malformed request body" |
| Token ausente, manipulado o de un usuario inexistente | 401 | "Unauthenticated user" (o "Missing session header Authorization") |
| Ticket o devolución inexistente o ajeno | 404 | mensaje del recurso |
| Error interno (BD, grafo) | 500 | "Error processing the message" (sin detalles internos; se loguean con `conversationId`) |
| Usuario por encima del límite de turnos (`copilot.rate-limit`: 10 por minuto, 150 por día) | 429 + cabecera `Retry-After` (segundos) | "Too many messages, try again in N seconds" |
| Gemini no disponible / cuota | 503 | "The assistant is unavailable, try again in a few minutes" |

```java
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(LlmUnavailableException.class)
    ProblemDetail llmDown(LlmUnavailableException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The assistant is unavailable, try again in a few minutes");
    }
    // ... resto de handlers
}
```

## Concurrencia y timeouts

- **Un turno por conversación a la vez:** si el usuario envía dos mensajes seguidos, el frontend deshabilita el input hasta recibir respuesta y, en el backend, `ConversationTurns` ejecuta los turnos de una misma conversación de uno en uno (en memoria, como el checkpointer).
- **Timeout del modelo:** el `ChatModel` de Gemini se configura con `langchain4j.gemini.timeout` (30 s) y, por encima, `RetryingChatModel` reintenta según `copilot.llm-retry` (hasta 4 intentos); el turno completo (router + tools + respond ≈ 2-3 llamadas LLM) debe quedar por debajo del timeout del frontend (60 s).

## CORS

En `dev`, Angular corre en `http://localhost:4199` y el backend en `:8079` → o bien `@CrossOrigin`/configuración CORS para `localhost:4199`, o bien (recomendado) **proxy de Angular** (`proxy.conf.json` → `/api` → `localhost:8079`), que es lo que asume [08 — Frontend](08-frontend-angular.md). En Kubernetes el Ingress sirve frontend y API bajo el mismo host, así que no hay CORS.

## Extensión futura: streaming (SSE)

No se implementa en el prototipo, pero la API lo deja previsto: un `GET /api/copilot/chat/stream` con `text/event-stream` emitiría eventos `node` (progreso: "consultando tus pedidos…") y `token`. LangGraph4j lo soporta vía `graph.stream(...)` (`AsyncGenerator<NodeOutput<State>>`), por lo que no exige rediseño del grafo.
