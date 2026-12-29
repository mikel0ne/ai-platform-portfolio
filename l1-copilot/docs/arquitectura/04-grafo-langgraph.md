# 04 — El grafo LangGraph4j

Documento central del agente. Define el estado, los nodos, las aristas y el ciclo conversacional, usando estrictamente la API de **LangGraph4j** (`org.bsc.langgraph4j`): `StateGraph`, `AgentState`, `Channels`, `node_async`/`edge_async`, `CompiledGraph`, checkpointers. Referencia: documentación oficial de LangGraph4j.

## Topología del grafo

```mermaid
graph TB
    START((START)) --> router

    router{{"router<br/>(LLM: intención + foco/<br/>navegación/confirmación)"}}

    router -->|"CANCEL / RETURN / SUPPORT<br/>acción fresca (revalidar)"| verify
    router -->|"TRACKING/CANCEL/RETURN/<br/>SUPPORT sin foco"| resolve_order
    router -->|TRACKING con foco| tracking
    router -->|CANCEL con foco en curso| cancel_check
    router -->|RETURN con foco en curso| return_check
    router -->|SUPPORT genérica| support
    router -->|TICKETS| tickets
    router -->|FAQ| faq
    router -->|CHATTY| chatty
    router -->|OTHER| fallback
    router -->|"acción explícita aceptada<br/>(tarjeta o botón, sin LLM)"| tracking
    router -->|"acción explícita aceptada"| cancel_check
    router -->|"acción explícita aceptada"| return_check
    router -->|"acción explícita que no encaja"| stale_action
    stale_action["stale_action<br/>(no ejecuta nada; avisa, o repite el recibo<br/>si es la última acción ejecutada)"] --> respond

    verify{{"verify<br/>(LLM: SURE / DOUBT / REJECT<br/>sobre la decisión del router)"}}
    verify -->|SURE → ejecuta| tracking
    verify -->|SURE| cancel_check
    verify -->|SURE| return_check
    verify -->|SURE, o DOUBT al cancelar/devolver<br/>(falta foco)| resolve_order
    verify -->|SURE| support
    verify -->|DOUBT o REJECT| clarify
    router -->|"juez sin veredicto"| respond

    clarify["clarify<br/>(pre-arma el gate / pide concretar)"] --> respond

    resolve_order["resolve_order<br/>(tool: getRecentOrders<br/>o mapea respuesta del usuario)"]
    resolve_order -->|resuelto e intent=TRACKING| tracking
    resolve_order -->|resuelto e intent=CANCEL| cancel_check
    resolve_order -->|resuelto e intent=RETURN| return_check
    resolve_order -->|resuelto e intent=SUPPORT| support
    resolve_order -->|ambiguo: preguntar| respond

    tracking["tracking<br/>(tool: trackShipment)"] --> respond

    cancel_check["cancel_check<br/>(tool: checkCancellable)"]
    cancel_check -->|confirmado por usuario| cancel_exec
    cancel_check -->|pedir confirmación / no cancelable| respond
    cancel_exec["cancel_exec<br/>(tool: cancelOrder)"] --> respond

    return_check["return_check<br/>(tool: checkReturnable)"]
    return_check -->|confirmado por usuario| return_exec
    return_check -->|pedir confirmación / no devolvible| respond
    return_exec["return_exec<br/>(tool: requestReturn)"] --> respond

    support["support<br/>(gate de incidencia;<br/>tool: createTicket cuando completo)"] --> respond

    tickets["tickets<br/>(tool: lista los tickets del usuario)"] --> respond

    faq["faq<br/>(base de conocimiento estática:<br/>faq.md vía FaqKnowledgeBase)"] --> respond

    chatty["chatty<br/>(charla informal: respuesta<br/>neutra, no toca el negocio)"] --> respond

    fallback["fallback<br/>(capacidades; o modo aclaración<br/>sobre el pedido en foco)"] --> respond

    respond["respond<br/>(LLM: redacta la respuesta<br/>final del turno en español)"] --> END((END))
```

Puntos clave:

- **Cada turno HTTP recorre el grafo de `START` a `END`** (ADR-2). El "ciclo" conversacional se materializa entre turnos: el grafo termina con una pregunta, el checkpointer conserva el estado y el siguiente mensaje del usuario reentra por `router`, que ahora ve en el estado que hay una clarificación pendiente.
- **17 nodos** en total: `router, verify, clarify, resolve_order, tracking, cancel_check, cancel_exec, return_check, return_exec, support, tickets, faq, chatty, fallback, respond, blocked, stale_action`.
- **`verify` es la red de seguridad de las acciones frescas** (CANCEL/RETURN/SUPPORT sin gestión ya en curso): re-lee la decisión del router y devuelve `SURE` (ejecuta), `DOUBT` o `REJECT` (los dos → `clarify`; solo `DOUBT` deja la acción ofrecida). Si la duda es al cancelar o devolver y no se sabe el pedido, enseña la lista: elegir no ejecuta nada y la tarjeta sigue haciendo falta. En TRACKING, `DOUBT` sigue adelante con tono tentativo. Una navegación o una gestión ya en curso **no** se revalidan (ver `navigating`/`awaiting`).
- `resolve_order` es el **subflujo reutilizable de desambiguación**: lo comparten TRACKING, CANCEL, RETURN y las incidencias SUPPORT que son sobre un pedido (ver [Identificar el pedido como paso previo también en SUPPORT](#identificar-el-pedido-como-paso-previo-también-en-support)).
- `respond` es el único nodo que redacta texto para el usuario: centraliza tono, idioma y formato.

> **Las aristas condicionales no viven en `SupportAgentGraph`**, sino en la clase aparte
> [`SupportRouting`](../../backend/src/main/java/io/github/mikel0ne/l1copilot/agent/SupportRouting.java)
> como funciones estáticas puras (`fromRouter`, `fromVerify`, `fromResolveOrder`,
> `fromCancelCheck`, `fromReturnCheck`) con constantes `TO_*` para los destinos.

## El estado: `SupportState`

Extiende `org.bsc.langgraph4j.state.AgentState`. El `SCHEMA` solo declara **un canal explícito**: `history`, con un reductor que acumula (`appendCapped`: acumula hasta 20 turnos y, al superarlos, conserva los últimos 10). El historial guardado contiene solo los mensajes del usuario y las respuestas finales del agente; cada LLM ve una ventana de él (`copilot.history.classifier|responder.size`, 6 por defecto, 9 como máximo: `ConversationHistoryProperties`). El resto de claves usan el comportamiento por defecto (`Channels.base` = reemplazo) y se **leen** con `value(clave, default)`; no se declaran en el `SCHEMA`. Todos los valores son tipos serializables simples (String, Long, Boolean, listas de DTOs) para que el checkpointer no necesite serializers a medida.

```java
public class SupportState extends AgentState {

    // ÚNICO canal declarado: el historial se ACUMULA (con tope). Lo demás es base (reemplazo).
    public static final Map<String, Channel<?>> SCHEMA = Map.of(
        "history", Channels.<List<Turn>>base(SupportState::appendCapped, ArrayList::new)
    );

    public SupportState(Map<String, Object> initData) { super(initData); }

    // --- Identidad y turno ---
    public String userId();          // lo fija la capa HTTP, jamás el LLM
    public String userMessage();     // último mensaje del usuario (este turno)
    public Treatment treatment();    // registro tú/usted (lo siembra el servicio)
    public List<Turn> history();     // solo mensajes del usuario y respuestas finales del agente

    // --- Intención y foco ---
    public Intent intent();                    // TRACKING|CANCEL|RETURN|SUPPORT|TICKETS|FAQ|CHATTY|OTHER|NONE
    public Optional<Intent> suspendedIntent(); // gestión en pausa por digresión FAQ/CHATTY
    public Optional<Intent> offeredIntent();   // gestión que el agente ofreció tras una duda (DOUBT)
    public Optional<Long> orderId();           // pedido en foco (comprometido; se lee de cualquier Number)
    public Optional<Long> proposedOrderId();   // foco propuesto por el router, sin comprometer (lo asciende verify)
    public List<String> candidates();          // pedidos ofrecidos para desambiguar (`#<id> descripción (estado…)`)
    public Awaiting awaiting();                // pregunta pendiente del turno anterior

    // --- Verificación y navegación ---
    public Verdict verdict();        // SURE|DOUBT|REJECT (lo fija verify; NONE si el turno no se verificó)
    public boolean tentative();      // avanzar con decisión solo "plausible" (suaviza el tono)
    public boolean navigating();     // BACK_TO_LIST/BACK_TO_MENU: no revalidar en verify
    public int clarifyAttempts();    // turnos ambiguos seguidos con gestión en curso

    // --- Acciones con confirmación (human-in-the-loop) ---
    public boolean cancellable();   public Optional<Long> pendingCancelId();
    public boolean returnable();    public Optional<Long> pendingReturnId();
    public Confirmation confirmation(); // YES|NO|NONE detectado por el router
    public boolean orderRelated();  // ¿la incidencia SUPPORT es sobre un pedido?
    public String ticketDraft();    // borrador de incidencia acumulado entre turnos

    // --- Salida del turno ---
    public String toolResult();   // ÚNICA fuente de datos del nodo respond
    public String reply();        // respuesta final del turno
    public boolean resolved();    // el turno cerró la gestión
    public List<OrderCardDto> orderCards();   // tarjetas para la UI
    public List<TicketCardDto> ticketCards();
    public List<ReturnCardDto> returnCards();
}
```

Enums de control (decisiones de flujo **en Java**, no en prompts):

```java
public enum Intent     { TRACKING, CANCEL, RETURN, SUPPORT, TICKETS, FAQ, CHATTY, OTHER, NONE }
public enum Awaiting   { NOTHING, ORDER_CHOICE, CANCEL_CONFIRM, RETURN_CONFIRM, TICKET_INFO, TICKET_CONFIRM }
public enum Verdict    { SURE, DOUBT, REJECT, NONE }                 // veredicto de verify (NONE: no se verificó)
public enum Confirmation { YES, NO, NONE }                           // confirmación detectada por el router
public enum Navigation { NONE, BACK_TO_LIST, BACK_TO_MENU, BACK }    // navegación jerárquica
public enum Treatment  { TU, USTED }                                 // registro de tratamiento
```

`awaiting` es la pieza que implementa el ciclo: indica **qué pregunta dejó pendiente el turno anterior**, para que el router del turno siguiente interprete el mensaje del usuario como respuesta a esa pregunta y no como una petición nueva (aunque también debe detectar cambios de tema: "déjalo, mejor cancela el otro").

> **Serialización:** el checkpointer serializa el estado. Mantener en el estado solo tipos serializables sencillos (String, Long, Boolean, records). Los `ChatMessage` de LangChain4j se guardan vía el `StateSerializer` correspondiente (LangGraph4j trae serializers para mensajes LC4j; ver los ejemplos oficiales de LangGraph4j).

## Construcción del grafo

El builder solo cablea nodos y aristas; **la lógica de las aristas vive en `SupportRouting`** (funciones estáticas puras + constantes `TO_*`). Constructor con los **17 nodos** reales:

```java
@Component
@RequiredArgsConstructor
public class SupportAgentGraph {

    private final RouterNode routerNode;
    private final VerifyNode verifyNode;
    private final ClarifyNode clarifyNode;
    private final ResolveOrderNode resolveOrderNode;
    private final TrackingNode trackingNode;
    private final CancelCheckNode cancelCheckNode;
    private final CancelExecNode cancelExecNode;
    private final ReturnCheckNode returnCheckNode;
    private final ReturnExecNode returnExecNode;
    private final SupportNode supportNode;
    private final TicketsNode ticketsNode;
    private final FaqNode faqNode;
    private final ChattyNode chattyNode;
    private final FallbackNode fallbackNode;
    private final RespondNode respondNode;
    private final BlockedNode blockedNode;
    private final StaleActionNode staleActionNode;

    public StateGraph<SupportState> build() throws GraphStateException {
        return new StateGraph<>(SupportState.SCHEMA, SupportState::new)
            .addNode("router",        node_async(routerNode))
            .addNode("verify",        node_async(verifyNode))
            .addNode("clarify",       node_async(clarifyNode))
            .addNode("resolve_order", node_async(resolveOrderNode))
            .addNode("tracking",      node_async(trackingNode))
            .addNode("cancel_check",  node_async(cancelCheckNode))
            .addNode("cancel_exec",   node_async(cancelExecNode))
            .addNode("return_check",  node_async(returnCheckNode))
            .addNode("return_exec",   node_async(returnExecNode))
            .addNode("support",       node_async(supportNode))
            .addNode("tickets",       node_async(ticketsNode))
            .addNode("faq",           node_async(faqNode))
            .addNode("chatty",        node_async(chattyNode))
            .addNode("fallback",      node_async(fallbackNode))
            .addNode("respond",       node_async(respondNode))
            .addNode("blocked",       node_async(blockedNode))
            .addNode("stale_action",  node_async(staleActionNode))

            .addEdge(START, "router")

            // Aristas extraídas a SupportRouting (funciones estáticas puras):
            .addConditionalEdges("router", edge_async(SupportRouting::fromRouter), Map.of(
                    TO_VERIFY, "verify",            TO_RESOLVE_ORDER, "resolve_order",
                    TO_TRACKING, "tracking",        TO_CANCEL_CHECK, "cancel_check",
                    TO_RETURN_CHECK, "return_check", TO_SUPPORT, "support",
                    TO_TICKETS, "tickets",          TO_FAQ, "faq",
                    TO_CHATTY, "chatty",            TO_FALLBACK, "fallback",
                    TO_BLOCKED, "blocked",          TO_STALE_ACTION, "stale_action",
                    TO_UNJUDGED, "respond"))

            .addConditionalEdges("verify", edge_async(SupportRouting::fromVerify), Map.of(
                    TO_TRACKING, "tracking",        TO_CANCEL_CHECK, "cancel_check",
                    TO_RETURN_CHECK, "return_check", TO_RESOLVE_ORDER, "resolve_order",
                    TO_SUPPORT, "support",          TO_CLARIFY, "clarify",
                    TO_FALLBACK, "fallback"))

            .addEdge("clarify", "respond")

            .addConditionalEdges("resolve_order", edge_async(SupportRouting::fromResolveOrder), Map.of(
                    TO_TRACKING, "tracking",        TO_CANCEL_CHECK, "cancel_check",
                    TO_RETURN_CHECK, "return_check", TO_SUPPORT, "support",
                    TO_ASK_USER, "respond"))

            .addConditionalEdges("cancel_check", edge_async(SupportRouting::fromCancelCheck), Map.of(
                    TO_CANCEL_EXEC, "cancel_exec",  TO_ASK_USER, "respond"))

            .addConditionalEdges("return_check", edge_async(SupportRouting::fromReturnCheck), Map.of(
                    TO_RETURN_EXEC, "return_exec",  TO_ASK_USER, "respond"))

            .addEdge("tracking", "respond")
            .addEdge("cancel_exec", "respond")
            .addEdge("return_exec", "respond")
            .addEdge("support", "respond")
            .addEdge("tickets", "respond")
            .addEdge("faq", "respond")
            .addEdge("chatty", "respond")
            .addEdge("fallback", "respond")
            .addEdge("blocked", "respond")
            .addEdge("stale_action", "respond")
            .addEdge("respond", END);
    }
}
```

> Nota: `TO_CANCEL_EXEC` vale literalmente `"execute"` (el resto de constantes coinciden con
> el nombre del nodo). El serializer es `SupportState::new` (no hay serializer a medida).

Las funciones de arista en `SupportRouting` son Java puro sobre el estado, p. ej.:

```java
public static String fromRouter(SupportState s) {
    return switch (s.intent()) {
        case TRACKING -> s.orderId().isPresent() ? TO_TRACKING : TO_RESOLVE_ORDER;
        case CANCEL   -> routeAction(s, TO_CANCEL_CHECK);   // acción fresca → verify; en curso → check
        case RETURN   -> routeAction(s, TO_RETURN_CHECK);
        case SUPPORT  -> supportNeedsOrder(s) ? TO_RESOLVE_ORDER : routeAction(s, TO_SUPPORT);
        case TICKETS  -> TO_TICKETS;
        case FAQ      -> TO_FAQ;
        case CHATTY   -> TO_CHATTY;
        default       -> TO_FALLBACK;
    };
}
// fromVerify: SURE → destino real; REJECT, y DOUBT en una acción → TO_CLARIFY
// (DOUBT en cancelar o devolver sin pedido → TO_RESOLVE_ORDER: enseñar la lista no ejecuta nada)
```

Imports estáticos relevantes: `org.bsc.langgraph4j.StateGraph.START`, `...END`, `node_async`, `edge_async`, y las constantes `SupportRouting.TO_*`.

El verificador (`Verifier`, usado por `VerifyNode`) tiene tres backends que se eligen por `copilot.verifier.backend`: `gemini-decision-2` (por defecto, API de decisiones de Gemini), `clef-2` (Cloudflare Workers AI) y `gemini` (el modelo determinista de LangChain4j). Los tres usan los mismos prompts (`read_verifier.txt` / `action_verifier.txt`) y el mismo veredicto; los dos primeros lo reciben como una pregunta tipada SURE/DOUBT/REJECT, y un `SURE` cuya probabilidad queda por debajo de `copilot.verifier.sure-threshold` (0,9) cuenta como `DOUBT`. En los 35 casos de la evaluación, `gemini-decision-2` con ese umbral acierta los 35 y `clef-2`, 29. Si falla, contesta su respaldo (ver «Respaldos de los modelos»).

## Contrato de los nodos

Cada nodo es una clase Spring (`@Component`) que implementa `NodeAction<SupportState>`: recibe el estado y devuelve **solo las claves que actualiza** (LangGraph4j las fusiona según el `SCHEMA`).

### `router` — clasificación de intención + extracción

`RouterNode` es un orquestador fino (`apply`, `classify` y la preparación de las entradas del prompt) que delega en cinco clases de paquete (`agent/node`, sin `@Component`):

| Clase | Responsabilidad |
|---|---|
| `RouterActions` | Acciones explícitas de la UI (campos estructurados `action` + `orderId`) resueltas en código, sin LLM, juez ni verificador: confirmar/descartar cancelación o devolución y selección de tarjeta de pedido. |
| `RouterNavigation` | `BACK_TO_LIST` / `BACK_TO_MENU` / `BACK` (resuelve el nivel de un `BACK`). Retorno anticipado: libera el foco y no aplica el resto de políticas. |
| `RouterTurn` | Contexto del turno: estado de inicio de turno, decisión del LLM y actualizaciones acumuladas; escrituras tipadas y lecturas `effective…` que ven lo ya escrito en este turno. |
| `RouterPolicies` | Pasos ordenados que traducen la decisión en actualizaciones de estado (ver abajo). |
| `OrderCandidates` | Contrato de formato y reconocimiento de los `candidates` (`#<id> descripción (estado…)`); lo usan `ResolveOrderNode` (los genera), `RouterNode` (los genera también desde la BD para el prompt) y `RouterActions` (comprueba que un id está ofrecido). |

El flujo de `RouterNode.apply` es: acción explícita (si `state.action()` viene informada, se resuelve y termina aquí) → clasificación con LLM (una salida no parseable degrada a `OTHER`) → `AssentGuard` → navegación → políticas. Las acciones y la navegación terminan el turno antes de llegar a las políticas. Si el modelo del router falla, el turno da 503 y `ConversationService` retira del historial el mensaje, que el juez aún no había resuelto.

**Pedidos recientes en el prompt.** Salvo mientras el cliente elige de una lista, el router recibe siempre los pedidos recientes del usuario (`OrderService.getRecentOrders`, ya filtrados por usuario, formato de `OrderCandidates`), no los `candidates` guardados: `tracking` y `cancel_check` los borran del estado, y sin la lista «quiero cancelar el pedido del ratón» no podía devolver `orderId`. También con una tarjeta pendiente: sin ellos, «mejor devuélveme el monitor» se atribuía al pedido de la tarjeta. En `ORDER_CHOICE` se mantiene la lista del estado, que es la que el cliente ve. `IntentPromptAssembler` monta para esa lista `context_recent_orders` y `rule_listed_orders` (no son parte del prompt original medido; los 7 prompts medidos no cambian). Un número citado que no está en la lista se devuelve tal cual y el camino normal responde «no existe el pedido».

Orden de las políticas (importa, está fijado por dependencias de lectura): `suspendForDigression` (retorno anticipado) → `resumeAfterDigression` → `recordIntent` → `dropTicketDraft` → `moveFocus` → `bindConfirmation` → `countClarifyAttempts`. El descarte del borrador va antes que el foco porque `routesToVerify` lee el `awaiting` y el borrador *efectivos*; el foco va antes que la confirmación porque `answersPendingAction` lee el pedido que escribió el paso de foco (un sí o un no solo cuenta si responde a la acción y al pedido pendientes; si el cliente nombra otro, la tarjeta desaparece y se sigue con el nuevo).

El clasificador es la interfaz `IntentClassifier`, y su implementación (`GeminiIntentClassifier`) llama al modelo con el prompt de sistema ya montado y con **los valores que puede devolver en ese estado**. `IntentPromptAssembler` concatena los bloques de `src/main/resources/prompts/router/*.txt` según el estado (`AWAITING`, si hay foco y si hay candidatos) y sustituye los valores de estado en una sola pasada. Los bloques son la única fuente del prompt: cada estado descarta los que su paso pendiente no puede usar (el prompt de `NOTHING` baja un 16 %). Siete combinaciones de estado están medidas; las otras 13 se recortan con las mismas reglas pero no se han medido. El historial viaja en el mensaje de usuario, dentro de un cerco marcado como no fiable:

```java
public interface IntentClassifier {

    RouterDecision classify(String message, String currentIntent, String awaiting, String candidates,
                            String focusOrder, String history);

    record RouterDecision(String intent, Long orderId, String confirmation, String navigation,
                          boolean orderRelated) { ... }
}
```

`RouterOutputContract` manda esos valores a Gemini como esquema de respuesta (`responseSchema`, con `enum`) y los repite en el mensaje para los modelos que no admiten esquemas. Dependen del estado: `confirmation=YES` solo existe cuando hay una cancelación o una devolución por confirmar. Antes solo se pedía en palabras «un texto», y el modelo a veces rompía el JSON o inventaba un valor como `CONFIRMED`.

Los campos llegan como texto y se convierten con `Intent.fromLlm`, `Navigation.fromLlm`, etc. (`EnumParsing`, con `Locale.ROOT`; un valor desconocido degrada a un valor seguro).

> La **resolución de referencia** ("el portátil" → 123) se hace aquí porque el LLM ve los candidatos del estado. `resolve_order` solo se ocupa de buscar candidatos cuando aún no los hay.

#### Foco de pedido pegajoso (el agente no salta de pedido en pedido)

Una vez resuelto el pedido, `orderId` es el **foco** de la conversación y es *pegajoso*: mientras haya foco, todo lo que diga el usuario se interpreta sobre ese pedido —aunque cambie de intención ("no me ha llegado" abre una incidencia del **mismo** pedido, no salta a otro—. El foco solo se mueve en tres casos, todos deterministas (Java, no el prompt):

1. **Elección del menú** — `awaiting == ORDER_CHOICE`: el usuario elige uno de los candidatos ofrecidos.
2. **Cambio explícito** — el usuario nombra **otro** pedido (por número o descripción inequívoca); el router devuelve ese `orderId` y descarta el menú anterior.
3. **Salida explícita del foco** — `navigation == BACK_TO_LIST`, `BACK_TO_MENU` o `BACK`: se suelta el foco (`orderId`, `candidates` y `ticketDraft` a `MARK_FOR_REMOVAL`), pero con destinos distintos.

Dos invariantes lo sostienen: el router recibe el foco actual y, si el usuario no nombra otro pedido, devuelve `orderId = null` (conservar foco); y **los `candidates` se descartan en cuanto una skill resuelve** (tracking, cancelación o ticket), para que el router no pueda "reelegir" del menú anterior por parecido temático. Esto es lo que evitaba el salto observado en la demo (`#789` consultado → "no lo he recibido" → el modelo reelegía `#123` del menú aún presente). Cubierto por `RouterPoliciesTest`, `RouterNodeTest` y los escenarios de foco de `SupportAgentFlowTest`.

##### Navegación jerárquica: `BACK_TO_LIST`, `BACK_TO_MENU` y `BACK`

La conversación tiene tres niveles: **Menú principal** (capacidades) → **Listado de pedidos** → **Pedido concreto (foco)**. Hay tres señales de navegación:

- **`BACK_TO_LIST`** (explícito: "mis pedidos", "ver todos", "otro pedido", "enséñame el listado"): el router fuerza `intent=TRACKING` (o `CANCEL` si la gestión en curso era una cancelación), de modo que con `orderId` vacío la arista cae en `resolve_order`, que re-ofrece el listado de pedidos.
- **`BACK_TO_MENU`** (explícito: "menú principal", "volver al inicio", "empezar de nuevo"): el router fuerza `intent=OTHER`, de modo que `fromRouter` cae siempre en `fallback`, que presenta de nuevo las capacidades del asistente (incluida la invitación a hacer preguntas generales tipo FAQ).
- **`BACK`** ("atrás" / "volver" a secas, sin decir destino): significa **subir exactamente un nivel**. El LLM **no** decide el destino; lo resuelve `RouterNavigation.destination(...)` según el nivel real. La clave es distinguir si la conversación está **por debajo del listado** (trabajando un pedido concreto) o **en el propio listado**:
  - **Por debajo del listado** → `BACK_TO_LIST` (se vuelve al listado). Es así cuando hay un pedido en **foco real** (`orderId`) **o** cuando se está iniciando una gestión sobre un pedido elegido del listado cuyo **foco aún no se ha comprometido** (foco diferido): `verify` no lo ascendió —p. ej. devolvió DUDA y mandó a `clarify`— y `proposedOrderId` es efímero, así que `orderId` quedó vacío PERO el listado sigue ahí (`candidates`) y ya no estamos eligiendo (`awaiting != ORDER_CHOICE`).
  - **En el propio listado** (`awaiting == ORDER_CHOICE`, eligiendo todavía) o sin nada → `BACK_TO_MENU` (se sube al menú).

Antes, el LLM decidía el destino de un "atrás" según *foco **o** candidatos presentes*. Eso provocaba el bug reportado: estando **ya en el listado** (hay candidatos pero ningún foco), un "atrás" se clasificaba como `BACK_TO_LIST` y **re-pintaba el mismo listado** en bucle, sin subir nunca al menú. Al delegar el nivel al router (que conoce el estado real con certeza), "atrás" siempre sube un nivel y nunca se queda atascado. Además el LLM ya no tiene que adivinar el destino —solo detectar la intención de volver—, lo que evita el caso en que devolvía `navigation=NONE` y el agente respondía "pero ¿entonces qué quieres?".

El discriminante `awaiting != ORDER_CHOICE` es lo que separa "estar en el listado" de "estar por debajo con el foco diferido sin comprometer", y evita reintroducir aquel bucle: en el listado seguimos subiendo al menú; solo cuando se está iniciando una devolución/cancelación sobre un pedido ya elegido (y `verify` aún no fijó el foco) "atrás" vuelve al listado en lugar de saltarse un nivel hasta el menú —justo el foco que el usuario creía tener—.

> **"volver"/"atrás" a secas NO es navegación.** `BACK_TO_MENU` solo se dispara con peticiones explícitas de reseteo ("menú principal", "volver al inicio", "empezar de nuevo"). Frases como "¿qué puedo hacer?", "ayuda" o un "volver" suelto en mitad de una gestión **no** son navegación: normalmente el usuario pregunta qué puede hacer *con el pedido en cuestión*. (Antes "qué puedo hacer" disparaba `BACK_TO_MENU` y secuestraba la conversación hacia el menú.)

#### Digresión FAQ/CHATTY con retorno (dialog-stack de 1 nivel)

Una consulta lateral —una pregunta general (`FAQ`) o un comentario de charla informal (`CHATTY`)— puede llegar **en mitad de una gestión** con algo pendiente (`awaiting != NOTHING`: eligiendo pedido, confirmando una cancelación o describiendo una incidencia). El patrón estándar es la **digresión con retorno**: se atiende y se retoma la tarea donde estaba.

Se implementa con un canal `suspendedIntent` (pila de un solo nivel; otra digresión encima no apila más):

1. **Suspensión** — el router detecta `FAQ`/`CHATTY` con `awaiting != NOTHING`: guarda la intención de la tarea en `suspendedIntent`, enruta a `faq`/`chatty` y **no toca** `orderId`/`candidates`/`ticketDraft`/`awaiting`. El nodo responde con `resolved=false` y `respond` cierra recordando lo que quedaba pendiente.
2. **Retorno** — al turno siguiente, el router pasa al clasificador el `suspendedIntent` como intención "vigente"; cuando el usuario retoma, el LLM mantiene la gestión —no la digresión— y el router descarta `suspendedIntent`.

Una digresión **sin** gestión pendiente es una consulta normal, no se suspende nada. Cubierto por `RouterPoliciesTest`, `RouterNodeTest` y `SupportAgentFlowTest` (`faqDigressionDuringOrderChoiceResumes`, `chattyDoesNotTouchBusiness`).

#### `chatty`: la charla informal no es negocio

`CHATTY` ("¿cómo te llamas?", "¿a qué hora cierras?", bromas) se responde de forma breve y neutra y, deliberadamente, **no toca ningún canal de negocio** (`orderId`, `awaiting`, `ticketDraft`). Como la acumulación del ticket vive solo en `SupportNode` y ningún nodo de negocio lee el `history`, la charla queda como "paja": se conserva en el historial para que la conversación tenga sentido, pero no influye en pedidos ni incidencias. Es la separación que pedía el caso de uso: distinguir la conversación social del estado de la tarea.

#### Ambigüedad con contexto: aclarar, no volver al menú

Antes, todo lo que el modelo no clasificaba con confianza caía en `OTHER → fallback`, que volcaba el menú de capacidades — un imán de "tirar para atrás" ante cualquier mensaje confuso. Ahora, si hay una gestión en curso (foco o `awaiting`) y el turno es ambiguo (`OTHER`), el router cuenta el intento en `clarifyAttempts` y `fallback` entra en **modo aclaración**: en vez del menú, pide concretar sobre el pedido en foco. Si se repite (`clarifyAttempts >= 2`), reorienta y sugiere volver al menú principal. Un turno claro reinicia el contador.

**Los turnos de una conversación van de uno en uno** (`ConversationTurns`): dos peticiones a la vez leerían el mismo paso pendiente. Es
un cerrojo en memoria, con el mismo alcance que el checkpointer (una réplica); lo que impide duplicar efectos está en la base de datos.

Dos piezas lo sostienen:
- **El foco no se suelta al no poder cancelar.** `cancel_check`, cuando un pedido no es cancelable, ya no borra `orderId`: el usuario sigue "sobre" ese pedido y puede preguntar otras cosas sin re-elegirlo.
- **El pedido en foco viaja como contexto.** `RespondNode` carga el pedido en foco (`OrderService.findOrder`) y lo pasa al `Responder` como `PEDIDO_EN_FOCO` (dato fiable, no inventado), junto al `TOOL_RESULT` y la pregunta. Así "este pedido", las dudas y las aclaraciones tienen el pedido como contexto.

Cubierto por `SupportAgentFlowTest` (`ambiguousWithFocusClarifiesThenEscalates`, `nonCancellableKeepsFocus`) y `RouterNodeTest` (`clarifyAttemptsTrackOnlyWithContext`).

#### Acciones explícitas de la interfaz (deterministas, sin LLM)

No todo turno es lenguaje natural. Un clic en una tarjeta o en un botón llega en la petición como **campos estructurados** (`action`: enum [`UiAction`](../../backend/src/main/java/io/github/mikel0ne/l1copilot/agent/UiAction.java), y el id de su objetivo: `orderId`, o `draftId` en las de un ticket), no como texto que haya que parsear; ver [06-api-rest](06-api-rest.md). `ConversationService` los siembra en el estado (`action`, `actionTargetId`) y descarta el texto del cliente, sustituyéndolo por una etiqueta generada en el servidor. `RouterNode` los resuelve con `RouterActions` **antes** del juez de seguridad, del clasificador y del verificador: no hay texto libre que juzgar. Un texto escrito a mano, aunque imite un botón, sigue el flujo normal.

- **`PICK_ORDER`** — válida con `awaiting=ORDER_CHOICE`, una petición de pedido en curso (`TRACKING`/`CANCEL`/`RETURN`/`SUPPORT`, o la suspendida por una digresión) y el id en la lista ofrecida. Fija el foco, cierra la pregunta y conserva la intención; `SupportRouting.needsVerify` no pide verificación cuando la acción fue aceptada, y el turno va directo a `tracking` / `cancel_check` / `return_check` / `support`.
- **`CONFIRM_CANCEL` / `ABORT_CANCEL` / `CONFIRM_RETURN` / `ABORT_RETURN`** — válidas solo con `awaiting` en la confirmación de esa acción y el mismo pedido en foco; resuelven `confirmation=YES/NO`. Una acción **irreversible** no depende de interpretar «sí/cancélalo»: el clic ES la autorización, y `cancel_exec` / `return_exec` siguen exigiendo `confirmation=YES` con el estado correcto.
- **`CONFIRM_TICKET` / `ABORT_TICKET`** — válidas solo con `awaiting=TICKET_CONFIRM` y el número del borrador que se está mostrando: una tarjeta con un texto anterior no crea nada. Escrito a mano solo confirma un asentimiento suelto («sí», «vale»), que resuelve `AssentGuard` sin LLM; para el router ese estado es `TICKET_INFO`, así que su prompt no cambia y él nunca puede confirmar.
- **Acción que no encaja** (falsificada, repetida, caducada o de otro pedido) — `actionAccepted=false` y el router la encamina a `stale_action` (`StaleActionNode`): no cambia nada del estado, informa de que esa opción ya no está vigente y, si había una confirmación pendiente, vuelve a mostrar su tarjeta con lo guardado (el pedido o el borrador); si se estaba eligiendo pedido, vuelve a mostrar el listado (`PendingStep`, compartido con `BlockedNode`). El hecho que recibe el Responder explica con naturalidad que la conversación avanzó desde que se mostró la opción (sin tono de error) y le pide ofrecer seguir; el front desactiva las tarjetas viejas y esto es la red de seguridad. Si lo que se repite es la última acción ejecutada (`LAST_EXECUTED`: un reintento del cliente porque se perdió la respuesta), no se dice que no se ha hecho nada: se devuelve el recibo original con sus tarjetas.

Patrón **human-in-the-loop** clásico: la decisión crítica es una acción explícita del usuario, determinista y testeable, no una inferencia probabilística. Cubierto por `RouterNodeTest` (acciones aceptadas y rechazadas), `SupportAgentFlowTest` (`cardPickTracksWithoutRouterOrVerifier`, `cardPickThenConfirmCancelsWithoutRouterOrVerifier`, `repeatedConfirmAfterCancellationGetsTheOriginalReceipt`), `SecurityInjectionTest` y `ChatControllerTest` (contrato).

#### Base de conocimiento estática: `faq.md` / `FaqKnowledgeBase`

La skill `faq` (intención `FAQ`: preguntas generales sobre envíos, devoluciones, pagos, garantía... que no son sobre un pedido concreto) no usa tools de dominio ni una llamada extra al LLM. `FaqKnowledgeBase` (`agent/llm`) carga una vez `classpath:faq.md` y `FaqNode` vuelca su contenido íntegro como `toolResult`; `respond` (regla 8) cita solo lo relevante para la pregunta del usuario, sin volcar el documento entero.

### `resolve_order` — desambiguación proactiva

```java
List<OrderSummary> recent = orderService.getRecentOrders(state.userId());
List<String> candidates = recent.stream().map(OrderCandidates::describe).toList();  // "#123 Portátil (IN_DELIVERY, pedido el ...)"

if (recent.isEmpty())
    return Map.of(TOOL_RESULT, "El usuario no tiene ningún pedido registrado.", AWAITING, NOTHING.name());

if (recent.size() == 1)                         // único candidato → autoselección
    return Map.of(ORDER_ID, recent.get(0).id(), CANDIDATES, candidates,
                  ORDER_CARDS, orderCards, AWAITING, NOTHING.name());

return Map.of(CANDIDATES, candidates,           // varios → preguntar
              ORDER_CARDS, orderCards,          // tarjetas para la UI
              AWAITING, ORDER_CHOICE.name(),
              TOOL_RESULT, "Pedidos recientes del usuario: ...");
```

### Identificar el pedido como paso previo también en SUPPORT

Toda gestión **sobre un pedido** identifica primero el pedido (vía `resolve_order`) antes de actuar. Para TRACKING, CANCEL y RETURN es intrínseco: no existen sin un pedido. Una incidencia **SUPPORT**, en cambio, puede ser sobre un pedido (algo llegó roto, no llegó, artículo equivocado, cobro de una compra…) o **genérica** (no puede acceder a su cuenta, error de la web sin compra, duda de facturación). Por eso SUPPORT no puede forzar siempre la identificación: hay que **saber primero si la incidencia es sobre un pedido**.

**Decisión de diseño — slot condicional, no sub-intent.** Siguiendo el patrón de la industria (Rasa *forms* con slots condicionalmente requeridos, Dialogflow *required parameters*, Lex *slot elicitation*, *function-calling* de LLMs), las **intenciones** modelan *qué quiere hacer* el usuario y los **slots** *qué datos necesita esa acción*. "Abrir incidencia" es una sola meta (intent SUPPORT); "¿sobre un pedido?" es un **atributo** de esa incidencia → un slot `orderRelated`, no un intent nuevo. Se descartó dividir en `SUPPORT_ORDER` / `SUPPORT_GENERAL` porque duplicaría toda la maquinaria común de SUPPORT (gate de 3 fases, umbral de verify, descarte de borrador, `MIN_DETAIL_LENGTH`) por un único booleano de diferencia, y obligaría al clasificador a comprometerse pronto con una categoría que a veces solo se sabe mirando los pedidos del usuario (trabajo del grafo, no del modelo). El slot encaja además con el grano del código: `confirmation` y `navigation` ya son slots secundarios emitidos junto al intent y consumidos por routing Java determinista. Si algún día los dos flujos divergen (colas humanas, SLAs, taxonomías), el slot se puede *promover* a sub-intent.

El clasificador (`IntentClassifier`) emite `orderRelated` y el routing (`SupportRouting.supportNeedsOrder`) decide: `orderRelated && sin foco` → `resolve_order` (identifica) → gate de incidencia; en caso contrario → `support` directo (incidencia genérica, `orderId=null`, que `SupportNode` ya soporta). Como en CANCEL/RETURN, tras identificar el pedido (autoselección o elección del menú) el turno re-pasa por `verify` y entra en el gate ya anclado al pedido.

**Refuerzos de robustez:**

- **Sesgo a `orderRelated=true` ante la duda.** El coste es asimétrico: un ticket sin asociar al pedido pierde justo la información que más sirve al agente humano; preguntar "¿cuál pedido?" de más es una fricción leve que el usuario puede declinar. Y SUPPORT, por su propia definición ("problema concreto con un producto o pedido"), está sesgado a pedidos.
- **Recuperación si el usuario lo declina.** Si en el menú de identificación dice "no es por ningún pedido, es mi cuenta", el clasificador mantiene SUPPORT con `orderRelated=false` y el routing cae solo en la incidencia genérica. No hace falta lógica extra: el slot lo resuelve.
- **Camino DOUBT (verify → clarify).** Cuando la incidencia es plausible pero ambigua, `clarify` pregunta de forma directa, no ejecuta nada y deja `offeredIntent=SUPPORT`: si el usuario acepta en el turno siguiente, el router recupera la oferta y `support` pide la descripción. Si además es sobre un pedido sin foco, la instrucción a `respond` pide identificar también el pedido, de modo que el ticket no quede suelto.

### `tracking`, `cancel_check`, `cancel_exec`, `return_check`, `return_exec`, `support`

Mismo patrón: invocan la tool Java correspondiente, vuelcan el resultado tipado en `toolResult` (y flags como `cancellable`, `returnable`, `resolved`), y actualizan `awaiting`:

- `cancel_check`: si el pedido es cancelable y `awaiting != CANCEL_CONFIRM`, deja `awaiting=CANCEL_CONFIRM` (pedirá confirmación). Si el usuario ya confirmó (el router detectó un "sí" con `awaiting=CANCEL_CONFIRM`), limpia `awaiting` y la arista manda a `cancel_exec`. Si el pedido **ya está entregado**, cancelar no aplica: el nodo instruye a `respond` para que reconduzca hacia una **devolución** (no hacia una incidencia).
- `return_check` / `return_exec`: **réplica exacta del flujo de cancelación, pero para devoluciones** (intención `RETURN`, pedidos en estado `DELIVERED`). `return_check` valida la regla `isReturnable()` en Java; si procede y aún no hay confirmación, marca `pendingReturnId` y deja `awaiting=RETURN_CONFIRM` para que la UI muestre el botón de confirmación. Tras el clic, `return_exec` llama a `requestReturn`, pone el pedido en estado `RETURN_REQUESTED` y emite una **tarjeta-enlace a la etiqueta de devolución** (`returnCards`), igual que `support` emite el enlace al ticket. Si el pedido **ya está en devolución** (`RETURN_REQUESTED`) —el usuario vuelve sobre él o pide "muéstrame la etiqueta"— `return_check` no reinicia nada pero **re-emite la tarjeta-enlace** para que pueda abrir o reimprimir la etiqueta. Una devolución **nunca** se gestiona como incidencia: tiene su propia vía.
- `support`: **nunca crea la incidencia "a lo loco"**: antes de pedir nada, el verificador comprueba que el mensaje es de verdad una petición de incidencia (REJECT o DOUBT preguntan y no guardan nada). Después redacta siempre el borrador, y el redactor dice además si el texto cuenta qué ha pasado (`problemDescribed`): no hay traspaso directo a una persona, y un mensaje largo que solo se queja o pide un agente no da tarjeta. Si no lo cuenta, guarda el texto en `ticketDraft`, deja `awaiting=TICKET_INFO` y pide con qué pedido o producto es y qué ha ocurrido (la segunda vez, con un ejemplo). El siguiente mensaje se **une** a lo anterior. Si el redactor falla o no contesta ese campo, decide la longitud (60 caracteres). Cuando hay problema (aunque el mensaje sea corto) guarda asunto y descripción en `ticketPreview` y deja `awaiting=TICKET_CONFIRM`: el cliente ve la tarjeta y **solo al confirmarla** se llama a `createTicket`, con ese mismo texto, y se marca `resolved=true`. Cada borrador lleva una clave propia (`ticketDraftKey`) que es única en la tabla: confirmarlo dos veces devuelve la misma incidencia. Un mensaje que no se entiende deja el borrador como estaba y vuelve a mostrar su tarjeta. Si añade más datos, se redacta otro borrador con otro número, y la tarjeta se mantiene aunque lo añadido no cuente nada. Cuando hubo que elegir pedido, el problema que se redacta es el mensaje original (`supportRequest`), no el clic. Si el usuario rechaza la incidencia o pide otra cosa, el **router** descarta el borrador (`ticketDraft`) y reencamina el turno: el nodo `support` ni se entra.

### `respond` — redacción única de la respuesta

Tras ejecutar una acción (`cancel_exec`, `return_exec` o la creación en `support`) la respuesta es el **recibo** que deja el
nodo en `receipt`, escrito en código (`Receipts`, tú/usted) y sin llamar al LLM: la acción ya está confirmada en la base de
datos y un fallo del modelo no puede convertirla en un 503 (`ExecutionReceiptTest`). También lo escribe el código cuando la acción confirmada se rechaza porque el pedido cambió de estado
entretanto: el texto dice el estado real y que no se ha cambiado nada. En el resto de turnos redacta el LLM:

```java
Responder writer = state.intent() == Intent.CHATTY ? chattyResponder : responder;   // CHATTY usa el modelo de temperatura 0.7

String reply = writer.write(
        state.intent().name(), state.awaiting().name(),
        state.toolResult().isBlank() ? "(sin datos)" : state.toolResult(),   // única fuente de datos
        state.userMessage(),
        !state.orderCards().isEmpty() || !state.ticketCards().isEmpty(),      // cardsShown
        describeFocusOrder(state), state.treatment().name(), state.tentative(),
        history.responder().render(state.history()));

return Map.of(REPLY, reply, HISTORY, List.of(Turn.agent(reply)));   // history acumula; reply reemplaza
```

El prompt de sistema del `Responder` está en `prompts/responder.txt`.

Regla del prompt de `respond`: *"Responde únicamente con la información de TOOL_RESULT. Si AWAITING es ORDER_CHOICE, formula la pregunta de elección listando los pedidos. Si es CANCEL_CONFIRM, pide confirmación explícita sí/no. Nunca inventes estados de pedido."*

> **Registro tú/usted (`treatment`).** El asistente unifica el tono de **todos** los mensajes con un registro derivado de la edad del usuario (`TreatmentPolicy`, umbral `app.treatment.formal-age-threshold`, 60 por defecto): por debajo, tuteo simpático; a partir del umbral, trato de usted amable. `ConversationService` lo siembra en el estado cada turno; `RespondNode` lo pasa al `Responder` como `TRATAMIENTO` (regla 0 del prompt, obligatoria y sin mezclar registros). Los pocos textos hardcodeados (p. ej. el título del botón de cancelación, o el saludo del frontend) tienen sus dos variantes. Antes el botón tuteaba y el LLM trataba de usted en la misma pantalla: justo la incoherencia que esto elimina.

> **Semántica de las tarjetas (`cardsShown`).** Una misma señal "hay tarjetas debajo" cubre dos situaciones opuestas, y el prompt debe distinguirlas por `awaiting`, no solo por `cardsShown`:
> - `awaiting = ORDER_CHOICE` → las tarjetas son un **menú para elegir**: el texto pide sobre cuál actuar.
> - cualquier otro `awaiting` (típicamente `NOTHING`, tras `tracking`/`cancel_exec`) → las tarjetas **ilustran el pedido sobre el que ya se informa**: el texto transmite el resultado (estado del envío, cancelación…) y **no** vuelve a pedir que se elija.
>
> Sin esta distinción, al seleccionar un pedido del menú el modelo veía de nuevo una tarjeta "clicable" y re-preguntaba "¿sobre cuál quieres informarte?" en lugar de dar el estado del envío. Los tests de flujo no lo detectaban porque el responder de prueba (`ECHO[toolResult]`) no ejecuta el prompt real; es un riesgo conocido de redacción que vive solo en el prompt.

> **Devolución sin ruido de cancelación.** Cancelación y devolución son vías separadas, y el prompt las cruza **solo en la dirección que el usuario plantea**:
> - Usuario pide **cancelar** un pedido ya entregado → cancelar no aplica; el responder le hace ver que ese procedimiento ya no es posible y le ofrece la **devolución** (regla derivada de `cancel_check`, ver arriba).
> - Usuario pide **devolver** y no ha mencionado la cancelación → el responder va **directo** a la vía de devolución y **no** introduce el tema de la cancelación. Anticipar "ya no se puede cancelar" cuando nadie lo ha pedido solo confunde.
>
> Esta es la **regla simétrica** añadida al system prompt de `Responder`. Importante: el `toolResult` de `return_check` ya era correcto (solo habla de devolución); la fuga venía del prompt, que describía el ciclo del pedido emparejando siempre cancelación y devolución. Encaja con la norma de redacción de prompts: se dan **indicaciones** de qué comunicar, no respuestas literales, y no se sacan temas que el usuario no ha planteado.

## Compilación, checkpointer y memoria conversacional

```java
@Configuration
public class AgentConfig {

    @Bean
    public BaseCheckpointSaver checkpointSaver(
            @Value("${copilot.checkpoints.max-conversations:1000}") int maxConversations,
            @Value("${copilot.checkpoints.max-per-conversation:10}") int maxPerConversation) {
        return new BoundedMemorySaver(maxConversations, maxPerConversation); // en memoria con tope (ADR-6)
    }

    @Bean
    public CompiledGraph<SupportState> supportAgent(SupportAgentGraph builder,
                                                    BaseCheckpointSaver saver) throws GraphStateException {
        return builder.build().compile(
            CompileConfig.builder()
                .checkpointSaver(saver)
                .build());
    }
}
```

`BoundedMemorySaver` conserva solo los últimos checkpoints de cada conversación y solo las conversaciones usadas más recientemente, para que un pod longevo no crezca sin límite.

Invocación por turno (en `ConversationService`):

```java
RunnableConfig config = RunnableConfig.builder()
        .threadId(threadId(userId, conversationId))   // "userId:conversationId": la clave de la memoria entre turnos
        .build();

Map<String, Object> input = new HashMap<>(SupportState.TURN_RESETS);   // campos efímeros a cero
input.put(SupportState.USER_ID, userId);
input.put(SupportState.TREATMENT, treatment.name());
input.put(SupportState.USER_MESSAGE, message);
input.put(SupportState.HISTORY, List.of(Turn.user(message)));

SupportState state = supportAgent.invoke(input, config)
        .orElseThrow(() -> new ConversationException("The graph returned no final state"));
```

El `threadId` incluye el `userId` porque el `conversationId` lo elige el cliente: así un usuario no puede reanudar la conversación de otro.

Con el mismo `threadId`, el checkpointer restaura `intent`, `candidates`, `awaiting`, `orderId`, etc. — así "El portátil" del segundo turno se entiende sin repetir nada.

## Respaldos de los modelos

El juez de seguridad (antes del router) corre por defecto en Cloudflare Workers AI (`clef-2`) y el verificador (nodo `verify`) en
`gemini-decision-2`. Cada uno tiene de respaldo al proveedor del otro, detrás del mismo `FallbackCircuitBreaker`
(`copilot.resilience.circuit-breaker`: `failure-threshold: 3`, `open-duration: 5m`):

- **Cerrado**: se llama al principal. Cualquier fallo (429/cuota, 5xx, timeout, error de E/S, respuesta no interpretable) se resuelve en
  esa misma petición con el respaldo y suma un fallo consecutivo; un acierto lo pone a cero.
- **Abierto** (tras 3 fallos seguidos): todas las llamadas van directas al respaldo durante `open-duration`, sin tocar el principal.
- **Semiabierto**: pasado ese tiempo, una sola llamada de prueba va al principal; si responde bien el circuito se cierra, si falla se reabre.

El respaldo del juez (`copilot.safety-judge.fallback`: `backend: gemini-decision`, `model: gemini-decision-2`) recibe el mismo prompt
(V1, V2 o V2B, según `copilot.safety-judge.prompt`) y devuelve una probabilidad, con su propio umbral (0,5) y su propio límite de 5 s.
Un mensaje que Gemini rechaza por su filtro de contenido cuenta como ataque. El del verificador (`copilot.verifier.fallback`) es
`clef-2`, con los mismos prompts y el mismo `sure-threshold`; sin credenciales de Cloudflare contesta `copilot.verifier.fallback.model`
(`gemini-3.1-flash-lite`, un modelo de chat con razonamiento mínimo y temperatura 0), y se apaga con `copilot.verifier.fallback.enabled`.
Si fallan los dos, el juez no da veredicto y el turno no se procesa (fail-closed), y el verificador falla el turno como modelo no
disponible. Sin credenciales de Cloudflare el juez usa `gemini-decision-2` directamente, con aviso; solo queda apagado si tampoco hay
respaldo. Los turnos atendidos por un respaldo lo dicen en los metadatos de la traza Langfuse `chat.turn`: `judgeBackend` =
`gemini-fallback`, `verifierBackend` = `clef-fallback` (ausentes cuando atendió el principal). El log registra con WARN cada apertura y
cierre del circuito.

### Respaldo del modelo principal (router, Responder, redactor de incidencias)

`copilot.llm-fallback` (`enabled: true`, `model: gemini-3.1-flash-lite`): cada `ChatModel` de rol es un `FallbackChatModel`.
Ante un 429 (también el de cuota diaria), un 5xx, un timeout o un error de E/S, la misma petición (mismos mensajes y JSON
schema) la resuelve el modelo de respaldo con la temperatura y el razonamiento del rol. Hay un solo circuito para todos los
roles (mismos parámetros que arriba), porque la cuota es por modelo. El principal no se reintenta; `copilot.llm-retry` se
aplica al respaldo, y si también falla el error llega como antes (modelo no disponible). Una petición rechazada (400), una
clave mala (401/403) o un nombre de modelo inexistente (404) no activan el respaldo ni cuentan para el circuito. El
verificador en backend `gemini` usa este mismo modelo. Si el principal ya es el de respaldo, no se envuelve.

En Langfuse cada generación muestra el modelo que respondió de verdad, y `chat.turn` lleva `routerBackend` /
`responderBackend` / `ticketBackend` = `gemini-fallback` (ausentes cuando respondió el principal).

### Qué modelo gasta cada componente y cuántas llamadas por turno

| Componente | Modelo | Llamadas por turno | Cuota que gasta |
|---|---|---|---|
| Juez de seguridad | Clef 2 (Cloudflare) | 1 por mensaje de texto libre (ninguna en acciones de botón) | neuronas de Cloudflare |
| Router (`IntentClassifier`) | `langchain4j.gemini.model-name` | 1 por mensaje de texto libre | Gemini del modelo principal |
| Verificador | `gemini-decision-2` | 1 solo en acciones frescas CANCEL / RETURN / SUPPORT | Gemini de `gemini-decision-2` |
| Responder | `langchain4j.gemini.model-name` | 1 | Gemini del modelo principal |
| Redactor de incidencias | `langchain4j.gemini.model-name` | 1 al redactar una incidencia | Gemini del modelo principal |
| Respaldo del modelo principal | `copilot.llm-fallback.model` | la misma llamada, solo si el principal no está disponible o su circuito está abierto | Gemini del modelo del respaldo |
| Respaldo del juez | `copilot.safety-judge.fallback.model` (`gemini-decision-2`) | 1 si Clef falla, no tiene credenciales o su circuito está abierto (más los reintentos) | Gemini de `gemini-decision-2` |
| Respaldo del verificador | Clef 2; sin credenciales de Cloudflare, `copilot.verifier.fallback.model` | 1 solo si `gemini-decision-2` falla o su circuito está abierto | neuronas de Cloudflare; sin ellas, Gemini del modelo del respaldo |

`gemini-decision-2` tiene su propia cuota, que comparten el verificador y el respaldo del juez: una caída de Clef no gasta la del modelo
principal. Si cae el principal, su respaldo gasta la de `gemini-3.1-flash-lite`.

## Observabilidad y testing del grafo

- **Logs por nodo** con el patrón `---NOMBRE---` (igual que los ejemplos oficiales de LangGraph4j); con `dev.langchain4j: DEBUG` ya activado en `application.yml` se ven además las llamadas al modelo.
- **Diagrama generado**: `graph.getGraph(GraphRepresentation.Type.MERMAID)` exporta la topología real; incluirlo en el README del repo y en CI para detectar derivas doc/código.
- **Tests sin LLM**: las aristas (`SupportRouting.fromRouter`...) son funciones puras sobre `SupportState` → tests unitarios triviales construyendo el estado con `Map.of`. Los nodos de tool se testean con repositorios H2.
- **Tests con LLM falso**: para el flujo completo, sustituir `IntentClassifier`/`Responder`/`Verifier` por fakes deterministas (`@MockitoBean`) y verificar la secuencia de nodos con `graph.stream(...)` inspeccionando `NodeOutput.node()`.
- **Evaluación contra el modelo real** (opt-in): `RouterEvalTest` (`ROUTER_EVAL=true`) y `RouterFailureE2eEvalTest` (`ROUTER_E2E_EVAL=true`), ver el README del proyecto.
