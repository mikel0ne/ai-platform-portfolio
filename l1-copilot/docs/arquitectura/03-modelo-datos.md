# 03 — Modelo de datos

## Diagrama entidad-relación

```mermaid
erDiagram
    USERS ||--o{ ORDERS : "realiza"
    USERS ||--o{ TICKETS : "abre"
    ORDERS ||--o{ TICKETS : "puede originar"

    USERS {
        varchar id PK "u-001"
        varchar name
        varchar email
        int age "decide tú/usted"
        varchar avatar_url
    }
    ORDERS {
        bigint id PK
        varchar user_id FK
        varchar description "ej. Portátil Lenovo ThinkPad"
        varchar status "CREATED|PAID|SHIPPED|IN_DELIVERY|DELIVERED|CANCELLED|RETURN_REQUESTED"
        date order_date
        date estimated_delivery
        varchar tracking_carrier "nullable"
        varchar image_url "nullable; foto del producto para las tarjetas"
        timestamp return_requested_at "nullable; cuándo se inició la devolución"
    }
    TICKETS {
        bigint id PK
        varchar user_id FK
        bigint order_id FK "nullable"
        varchar subject
        text description
        varchar status "OPEN|IN_PROGRESS|CLOSED"
        timestamp created_at
    }
```

Notas de diseño:

- **`USERS` es deliberadamente mínima**: solo existe para simular el login y dar realismo al seed. No hay contraseñas.
- **El envío se modela dentro de `ORDERS`** (`status` + `estimated_delivery` + `tracking_carrier`) en vez de una tabla `SHIPMENTS` aparte: el prototipo no necesita histórico de eventos de envío y simplifica las tools.
- **`TICKETS.order_id` es nullable**: una incidencia puede no estar ligada a un pedido ("no puedo entrar en mi cuenta").
- **`ORDERS.image_url`** (nullable): foto del producto que el frontend muestra en las tarjetas de pedido.
- Los turnos del agente no se guardan en la base de datos: la única fuente es la traza `chat.turn` de Langfuse (se exporta con `scripts/eval/langfuse_export.py`).

## Ciclo de vida del pedido y reglas de negocio

```
CREATED ──> PAID ──> SHIPPED ──> IN_DELIVERY ──> DELIVERED ──> RETURN_REQUESTED
   │          │
   └──────────┴────> CANCELLED
```

| Regla | Implementación |
|---|---|
| Solo se puede cancelar en `CREATED` o `PAID` | `OrderService.cancelOrder` — validación Java, devuelve resultado tipado con motivo del rechazo |
| Solo se puede devolver un pedido `DELIVERED` | `OrderService.requestReturn` — validación Java (`isReturnable()`); pasa el pedido a `RETURN_REQUESTED` |
| Cancelar y devolver son excluyentes | se cancela antes del envío y se devuelve tras la entrega; "cancelar" un pedido entregado se reconduce a devolución |
| Un pedido `CANCELLED` no se puede volver a cancelar | misma validación |
| El seguimiento de un pedido `CANCELLED` informa de la cancelación, no de envío | `OrderService.trackShipment` |
| Un usuario solo ve/opera sus propios pedidos | todas las queries filtran por `user_id` tomado del `AgentState`, ver [05 — Tools](05-tools-java.md) |

La enumeración Java:

```java
public enum OrderStatus {
    CREATED, PAID, SHIPPED, IN_DELIVERY, DELIVERED, CANCELLED, RETURN_REQUESTED;

    public boolean isCancellable() {
        return this == CREATED || this == PAID;
    }

    public boolean isReturnable() {
        return this == DELIVERED;
    }
}
```

## Entidades JPA

```java
@Entity
@Table(name = "orders")
@Getter @Setter @NoArgsConstructor
public class Order {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(nullable = false)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Column(name = "order_date", nullable = false)
    private LocalDate orderDate;

    @Column(name = "estimated_delivery")
    private LocalDate estimatedDelivery;

    @Column(name = "tracking_carrier")
    private String trackingCarrier;

    @Column(name = "image_url", length = 500)
    private String imageUrl;   // foto del producto para las tarjetas de la UI
}
```

> Las entidades llevan además validación declarativa (`@NotBlank`/`@NotNull`/`@Email`/`@Positive`);
> se omite aquí por brevedad.

```java
@Entity
@Table(name = "tickets")
@Getter @Setter @NoArgsConstructor
public class Ticket {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "order_id")
    private Long orderId;

    @Column(nullable = false)
    private String subject;

    @Column(nullable = false, length = 2000)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TicketStatus status; // OPEN, IN_PROGRESS, CLOSED

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
```

`User` es análoga (`id`, `name`, `email`, `age`, `avatarUrl`). La `age` decide el **tratamiento** (tú/usted) con el que el asistente se dirige al usuario (ver [04-grafo-langgraph.md](04-grafo-langgraph.md), sección de registro). Convención: **no usar Lombok `@Data` en entidades** (equals/hashCode peligrosos en JPA); usar `@Getter/@Setter`.

## Repositorios

```java
public interface OrderRepository extends JpaRepository<Order, Long> {
    List<Order> findTop3ByUserIdOrderByOrderDateDesc(String userId);
    Optional<Order> findByIdAndUserId(Long id, String userId); // siempre con userId: seguridad
}

public interface TicketRepository extends JpaRepository<Ticket, Long> {
    List<Ticket> findByUserIdOrderByCreatedAtDesc(String userId);
}
```

> **Regla:** ningún repositorio expone `findById` "a secas" hacia las tools; siempre variantes `...AndUserId` para que sea imposible saltarse el filtro de propiedad.

## DTOs de salida de las tools

Las tools no devuelven entidades JPA al LLM (evita lazy-loading, recursión y filtrado accidental de campos). Devuelven records compactos pensados para que el LLM los lea:

```java
public record OrderSummary(Long id, String description, String status,
                           LocalDate orderDate, String imageUrl) {}

public record ShipmentStatus(Long orderId, String description, String status,
                             LocalDate estimatedDelivery, String carrier, String imageUrl) {}

// Cancelación: comprobación (gate) y ejecución son DTOs separados
public record CancellationCheck(Long orderId, boolean cancellable, String status, String description) {}
public record CancellationResult(Long orderId, boolean cancelled, String reason) {}

// Devolución: mismo patrón check/result
public record ReturnCheck(Long orderId, boolean returnable, String status, String description) {}
public record ReturnResult(Long orderId, boolean returned, String reference, String reason) {}

public record TicketSummary(Long ticketId, String subject, String status, Long orderId, Instant createdAt) {}
public record TicketCreated(Long ticketId, String subject, String status, Instant createdAt) {}
```

> Estos records viven en `dto/result/`. El catálogo completo incluye `OrderSummary`,
> `ShipmentStatus`, `CancellationCheck`, `CancellationResult`, `ReturnCheck`, `ReturnResult`,
> `TicketSummary` y `TicketCreated`. (Las tarjetas para la UI son DTOs aparte en `dto/`:
> `OrderCardDto`, `TicketCardDto`/`TicketDetailDto`, `ReturnCardDto`/`ReturnLabelDto`,
> `ConfirmActionDto`.)

## Esquema y datos de prueba

El esquema lo gestionan las migraciones de Flyway de `backend/src/main/resources/db/migration`, que la aplicación ejecuta al
arrancar. Son las mismas para H2 (perfil `dev`) y para PostgreSQL:

| Migración | Contenido |
|---|---|
| `V1__baseline.sql` | las tres tablas, tal como estaban antes de usar Flyway |
| `V2__return_date_and_ticket_draft_key.sql` | `orders.return_requested_at` y `tickets.draft_key` (única) |

Una base anterior a Flyway ya tiene las tablas de V1: `baseline-on-migrate` la marca en la versión 1, aplica desde V2 y conserva
los datos (`SchemaMigrationTest` lo prueba sobre PostgreSQL). Un cambio de esquema es siempre un fichero nuevo; los ya aplicados
no se editan.

El seed sí está separado por motor (`data-h2.sql`, `data-postgresql.sql`), porque la aritmética de fechas no es portable
(`DATEADD` en H2, `INTERVAL` en PostgreSQL). Hay que mantener los dos iguales.

### Esquema resultante

```sql
CREATE TABLE users (
    id         VARCHAR(20)  PRIMARY KEY,
    name       VARCHAR(100) NOT NULL,
    email      VARCHAR(150) NOT NULL,
    age        INTEGER      NOT NULL,  -- decide el tratamiento tú/usted del asistente
    avatar_url VARCHAR(500)
);

CREATE TABLE orders (
    id                 BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    user_id            VARCHAR(20)  NOT NULL REFERENCES users(id),
    description        VARCHAR(255) NOT NULL,
    status             VARCHAR(20)  NOT NULL,
    order_date         DATE         NOT NULL,
    estimated_delivery DATE,
    tracking_carrier   VARCHAR(50),
    image_url          VARCHAR(500),
    return_requested_at TIMESTAMP
);

CREATE TABLE tickets (
    id          BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    user_id     VARCHAR(20)   NOT NULL REFERENCES users(id),
    order_id    BIGINT        REFERENCES orders(id),
    subject     VARCHAR(200)  NOT NULL,
    description VARCHAR(2000) NOT NULL,
    status      VARCHAR(20)   NOT NULL,
    created_at  TIMESTAMP     NOT NULL,
    draft_key   VARCHAR(36)   UNIQUE      -- borrador confirmado: confirmarlo dos veces no abre dos incidencias
);
```

### `data-h2.sql` (seed de demo; espejo de `data-postgresql.sql`)

```sql
-- Ana (28) → tuteo simpático; Luis (70) → trato de usted, amable.
INSERT INTO users (id, name, email, age, avatar_url) VALUES
  ('u-001', 'Ana García',   'ana@example.com', 28, '/assets/avatars/ana.jpg'),
  ('u-002', 'Luis Pérez',   'luis@example.com', 70, '/assets/avatars/luis.jpg');

-- u-001: el escenario de referencia (dos pedidos recientes, uno en reparto)
INSERT INTO orders (id, user_id, description, status, order_date, estimated_delivery, tracking_carrier) VALUES
  (123, 'u-001', 'Portátil Lenovo ThinkPad X1', 'IN_DELIVERY', CURRENT_DATE - 4, CURRENT_DATE + 1, 'SEUR'),
  (456, 'u-001', 'Ratón inalámbrico Logitech',  'PAID',        CURRENT_DATE - 1, CURRENT_DATE + 3, NULL),
  (789, 'u-001', 'Monitor 27" Dell',            'DELIVERED',   CURRENT_DATE - 30, CURRENT_DATE - 25, 'MRW');

-- u-002: para probar cancelaciones permitida y rechazada
INSERT INTO orders (id, user_id, description, status, order_date, estimated_delivery, tracking_carrier) VALUES
  (200, 'u-002', 'Teclado mecánico Keychron', 'CREATED', CURRENT_DATE,     CURRENT_DATE + 5, NULL),
  (201, 'u-002', 'Auriculares Sony WH-1000',  'SHIPPED', CURRENT_DATE - 2, CURRENT_DATE + 2, 'Correos');
```

> El seed usa fechas **relativas a `CURRENT_DATE`** para que la demo de "llegará mañana" funcione cualquier día.

### Configuración por perfil

| Perfil | BD | Inicialización |
|---|---|---|
| `dev` | H2 en memoria (`jdbc:h2:mem:copilot`) | `spring.sql.init.mode=always`, consola H2 activada en `/h2-console` |
| `local` | PostgreSQL del clúster (`postgres.local:15432`) | `spring.sql.init.mode=never` por defecto; `SQL_INIT_MODE=always` recarga el seed |
| `prod` | PostgreSQL (`SPRING_DATASOURCE_URL`, por defecto el de `infra`) | Flyway migra el esquema al arrancar; el seed se carga aparte con `l1-copilot/scripts/seed-l1-copilot-db.sh` (`mode=never`) |

Dependencias Maven asociadas: `spring-boot-starter-data-jpa`, `com.h2database:h2` (runtime), `org.postgresql:postgresql` (runtime). Detalle completo en [07 — Organización del código](07-organizacion-codigo.md).
