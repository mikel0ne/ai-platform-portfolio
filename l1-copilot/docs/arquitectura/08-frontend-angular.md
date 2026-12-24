# 08 — Frontend Angular

SPA mínima pero cuidada: una interfaz de chat con "login" simulado. Su único trabajo es conversar con `POST /api/copilot/chat`; toda la inteligencia vive en el backend.

## Decisiones

| Tema | Decisión |
|---|---|
| Versión | Angular 22 (standalone components, signals, control flow `@if/@for`) |
| Ubicación | carpeta `l1-copilot/frontend/` dentro del monorepo (simplifica la demo y el despliegue conjunto) |
| Estado | servicios con signals; sin NgRx (sobredimensionado aquí) |
| Estilos | CSS propio o Angular Material (a gusto); diseño tipo chat clásico |
| Comunicación | `HttpClient` + proxy de desarrollo (`/api` → `localhost:8079`); sin CORS |
| Login | selector de usuario de demo (datos de `GET /api/copilot/users`); al elegir uno se llama a `POST /api/copilot/login`; usuario y token firmado de demo se guardan en `sessionStorage` y el token se envía como `Authorization: Bearer` |

## Estructura

```
l1-copilot/frontend/
├── proxy.conf.json                  # { "/api": { "target": "http://localhost:8079" } }
├── src/app/
│   ├── app.component.ts             # shell: header con usuario activo + router-outlet
│   ├── app.routes.ts                # '' → Login, 'chat' → Chat (authGuard), 'tickets/:id' → detalle, 'returns/:id' → etiqueta de devolución
│   ├── core/
│   │   ├── models.ts               # interfaces TS (UserDto, ChatResponse, *Card, etc.)
│   │   ├── auth.service.ts          # usuario simulado (signal<UserDto|null>, sessionStorage)
│   │   ├── auth.guard.ts            # authGuard: protege la ruta 'chat'
│   │   ├── auth.interceptor.ts      # añade Authorization: Bearer a toda petición /api; ante un 401 limpia la sesión y vuelve al login
│   │   └── chat-api.service.ts      # POST /api/copilot/chat, GET /api/copilot/{users,tickets/:id,returns/:id}
│   ├── login/
│   │   └── login.component.ts       # tarjetas de usuarios demo → "entrar"
│   ├── ticket/
│   │   └── ticket-detail.component.ts   # página /tickets/:id (popup desde la tarjeta de ticket)
│   ├── returns/
│   │   └── return-label.component.ts    # página /returns/:id: etiqueta de devolución (dirección, referencia, código de barras)
│   └── chat/
│       ├── chat.component.ts        # orquesta la conversación
│       ├── chat-store.ts            # signals: messages[], sending, conversationId
│       ├── message-bubble.component.ts   # texto + tarjetas de pedido/ticket/devolución + botones de confirmación
│       └── typing-indicator.component.ts
```

## Modelo y servicios

```ts
// core/models.ts
export interface UserDto {
  id: string; name: string; age: number;
  avatarUrl?: string | null;
  formal: boolean;   // true → trato de usted (lo decide el backend según la edad)
}
export interface ChatRequest { conversationId: string; message: string; }
export interface ChatResponse {
  conversationId: string;
  reply: string;
  // Contrato correcto (debe reflejar el enum Intent del backend, incluido TICKETS):
  intent: 'TRACKING' | 'CANCEL' | 'RETURN' | 'SUPPORT' | 'TICKETS' | 'FAQ' | 'CHATTY' | 'OTHER' | 'NONE';
  resolved: boolean;
  orders?: OrderCard[];     // tarjetas de pedido (listado para elegir o detalle en foco)
  ordersSelectable?: boolean; // true → listado clicable; false → detalle en foco (no clicable)
  tickets?: TicketCard[];   // enlaces a incidencias creadas (popup /tickets/:id)
  returns?: ReturnCard[];   // enlaces a devoluciones iniciadas (popup /returns/:id)
  confirm?: ConfirmAction | null;  // botones de una operación irreversible (cancelación, devolución o incidencia)
}
export interface ChatMessage {            // modelo de UI
  from: 'user' | 'agent';
  text: string;
  intent?: ChatResponse['intent'];
  at: Date;
  orders?: OrderCard[];
  ordersSelectable?: boolean;
  tickets?: TicketCard[];
  returns?: ReturnCard[];
  confirm?: ConfirmAction | null;
}
```

```ts
// core/chat-api.service.ts
@Injectable({ providedIn: 'root' })
export class ChatApiService {
  private http = inject(HttpClient);

  users(): Observable<UserDto[]> {
    return this.http.get<UserDto[]>('/api/copilot/users');
  }

  send(req: ChatRequest): Observable<ChatResponse> {
    return this.http.post<ChatResponse>('/api/copilot/chat', req);
  }

  ticket(id: number): Observable<TicketDetail> {
    return this.http.get<TicketDetail>(`/api/copilot/tickets/${id}`);
  }

  returnLabel(id: number): Observable<ReturnLabel> {
    return this.http.get<ReturnLabel>(`/api/copilot/returns/${id}`);
  }
}
```

```ts
// core/auth.interceptor.ts — token de demo firmado (versión resumida; la real también limpia la sesión ante un 401)
export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const token = inject(AuthService).token();
  return next(token ? req.clone({ setHeaders: { Authorization: `Bearer ${token}` } }) : req);
};
```

## Lógica de conversación

```ts
// chat/chat-store.ts
@Injectable()
export class ChatStore {
  private api = inject(ChatApiService);

  readonly messages = signal<ChatMessage[]>([]);
  readonly sending = signal(false);
  readonly conversationId = crypto.randomUUID();   // ← threadId del grafo, uno por sesión de chat

  send(text: string) {
    if (this.sending() || !text.trim()) return;
    this.messages.update(m => [...m, { from: 'user', text, at: new Date() }]);
    this.sending.set(true);                        // bloquea el input: 1 turno en vuelo (ver doc 06)

    this.api.send({ conversationId: this.conversationId, message: text })
      .pipe(finalize(() => this.sending.set(false)))
      .subscribe({
        next: r => this.messages.update(m =>
          [...m, { from: 'agent', text: r.reply, intent: r.intent, at: new Date() }]),
        error: () => this.messages.update(m =>
          [...m, { from: 'agent', text: 'Ahora mismo no puedo atenderte, inténtalo de nuevo en unos minutos.', at: new Date() }]),
      });
  }

  newConversation() { /* regenera conversationId y limpia messages */ }
}
```

Detalles de UX que venden el prototipo:

- **Indicador "escribiendo…"** mientras `sending()` (el turno tarda 2-4 s por las llamadas a Gemini).
- **Badge de intención** discreto en cada burbuja del agente (`TRACKING`, `CANCEL`…) — hace visible el enrutamiento semántico en la demo.
- **Botón "Nueva conversación"** (regenera el `conversationId` → estado del grafo limpio).
- **Mensaje de bienvenida** local (no consume LLM): "Hola {{name}}, soy tu asistente. Puedo informarte de tus envíos, cancelar pedidos o abrir una incidencia."
- Las saltos de línea del agente se respetan (`white-space: pre-wrap`).

## Arranque en desarrollo

```bash
cd l1-copilot/frontend
npm ci
npm start            # ng serve en http://localhost:4199, /api → :8079 (proxy.conf.json)
```

Backend en paralelo: `GEMINI_API_KEY` exportada y `./scripts/start.sh` desde la raíz del repo (arranca backend y frontend), o `cd l1-copilot/backend && ./mvnw spring-boot:run` (necesita `platform-commons` instalado, ver el README del proyecto).

## Build de producción

`ng build` genera estáticos que sirve un **nginx** en Kubernetes (imagen en `docker/frontend.Dockerfile`, configuración nginx en `docker/frontend-nginx.conf`, desplegado con el chart `infra/charts/generic-app` parametrizado por `infra/values-l1-copilot-frontend.yaml`). El enrutado `/api → backend` lo hace el Ingress de Traefik (no nginx), de modo que la SPA usa rutas relativas y no necesita configuración por entorno. Ver guía completa en [`docs/infraestructura/05-frontend.md`](../infraestructura/05-frontend.md).

## Tests (mínimos exigibles)

- `ChatStore`: al enviar, añade mensaje del usuario, bloquea input, añade respuesta del agente (HttpTestingController).
- `authInterceptor`: añade `Authorization: Bearer` cuando hay token y limpia la sesión ante un 401.
- Smoke e2e manual guiado por la demo de los 3 escenarios (guion en el [plan, Fase 6](09-plan-implementacion.md)).
