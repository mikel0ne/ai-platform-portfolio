# 03 — Infra compartida (registry + PostgreSQL) y BD del proyecto

**Prerrequisitos:** guía 02 (Rancher Desktop operativo).
**Resultado:** namespaces `registry` e `infra` con sus respectivos pods, y la BD
`l1_copilot` creada dentro del Postgres compartido con el esquema + seed del proyecto.

| Componente | Script | Namespace | Acceso |
|---|---|---|---|
| Registry de imágenes | [`infra/scripts/02-setup-registry.sh`](../../../infra/scripts/02-setup-registry.sh) | `registry` | NodePort `localhost:30500` |
| PostgreSQL 16 (Alpine) | [`infra/scripts/03-setup-postgres.sh`](../../../infra/scripts/03-setup-postgres.sh) | `infra` | en-cluster `postgres.infra.svc.cluster.local:5432` · NodePort `localhost:15432` |
| BD del proyecto | [`l1-copilot/scripts/setup-l1-copilot-db.sh`](../../scripts/setup-l1-copilot-db.sh) | (dentro de Postgres) | BD `l1_copilot`, user `appuser` |

## 1. Registry de imágenes

```bash
bash infra/scripts/02-setup-registry.sh
```

Despliega `registry:2` en el namespace `registry` (PVC `registry-data`, Service NodePort
`30500`). No toca la configuración del daemon Docker: el nombre `https://registry.local`
lo configura después `infra/scripts/05-setup-registry-ingress.sh`, y `localhost:30500`
(HTTP) queda como acceso directo, que Docker ya trata como inseguro por ser `127.0.0.0/8`.

Verificación:

```bash
kubectl rollout status deploy/registry -n registry
curl -s http://localhost:30500/v2/_catalog        # {"repositories":[...]}
```

Uso (en builds posteriores): no se construye a mano. `deploy.sh` sube el último número
de la versión del componente (`l1-copilot/backend/pom.xml`, p. ej. `1.6.7 → 1.6.8`),
construye y empuja `registry.local/l1-copilot-backend:<esa versión>` con el contexto correcto
(`CONTEXT_BACKEND="l1-copilot/backend"`, declarado en `infra/projects/l1-copilot.env`):

```bash
infra/scripts/deploy.sh --project l1-copilot --component backend
curl -sk https://registry.local/v2/l1-copilot-backend/tags/list
```

El hostname canónico es `https://registry.local` (sin puerto, vía Traefik 443, certificado
autofirmado; `http://registry.local` responde 404). El NodePort `localhost:30500` (HTTP)
sigue disponible como fallback. Para que esto funcione,
el script
[`05-setup-registry-ingress.sh`](../../../infra/scripts/05-setup-registry-ingress.sh)
configura:
- IngressRoute Traefik `websecure` (cert por defecto) → svc `registry:5000`.
- `/etc/docker/daemon.json` y `/etc/rancher/k3s/registries.yaml` dentro de la WSL
  `rancher-desktop` con `registry.local` como `insecure-registry`.
- `/etc/hosts` (tanto en Windows vía `add-registry-host.ps1` como en la WSL).

Detalles completos y aviso de persistencia ante reset de Rancher: ver
[`infra/INFRA.md`](../../../infra/INFRA.md#4-registry-local).

## 2. PostgreSQL compartido

```bash
bash infra/scripts/03-setup-postgres.sh
```

Despliega `postgres:16-alpine` en el namespace `infra` con:

- Usuario admin: `appuser` · password: `<POSTGRES_PASSWORD>` · BD por defecto: `appdb`
  (credenciales en el Secret `postgres-credentials` del namespace `infra`).
- Persistencia: PVC de 1 Gi (`postgres-pvc`).
- Recursos contenidos: 100m/128Mi (requests), 500m/512Mi (limits).
- Service `postgres` (NodePort `15432`).

**DNS interno** para las aplicaciones: `postgres.infra.svc.cluster.local:5432`.

> **Opcional — acceso desde el host**:
> [`04-setup-postgres-ingress.sh`](../../../infra/scripts/04-setup-postgres-ingress.sh)
> añade un entrypoint TCP en Traefik y expone Postgres en `localhost:5432`
> (más natural que el NodePort `15432`). Combinado con `add-postgres-host.ps1` se llega
> a `postgres.local:5432`.

### Verificación

```bash
kubectl rollout status deploy/postgres -n infra
kubectl exec -n infra deploy/postgres -- psql -U appuser -d appdb -c "SELECT version();"
```

## 3. BD del proyecto: `l1_copilot`

El Postgres compartido nace vacío (solo con `appdb`). Cada proyecto crea **su BD**
dentro del mismo motor con dos scripts propios que se conectan vía `psql` directo
al NodePort `postgres.local:15432`:

| Script | Qué hace |
|---|---|
| [`l1-copilot/scripts/setup-l1-copilot-db.sh`](../../scripts/setup-l1-copilot-db.sh) | Crea la BD `l1_copilot` si no existe, aplica el esquema y al final llama al seed. Idempotente. |
| [`l1-copilot/scripts/seed-l1-copilot-db.sh`](../../scripts/seed-l1-copilot-db.sh) | Solo recarga el seed (`TRUNCATE` + `INSERT`). Útil cuando has corrompido los datos de demo o quieres reset. |

```bash
# Bootstrap completo (BD + esquema + seed)
bash l1-copilot/scripts/setup-l1-copilot-db.sh

# Solo esquema (sin datos)
bash l1-copilot/scripts/setup-l1-copilot-db.sh --no-seed

# Solo recargar el seed (BD ya existe)
bash l1-copilot/scripts/seed-l1-copilot-db.sh
```

Idempotencia:

1. La BD solo se crea si no existe.
2. El schema usa `CREATE TABLE IF NOT EXISTS`.
3. El seed (`data-postgresql.sql`) hace `TRUNCATE tickets` + `TRUNCATE orders` +
   `DELETE FROM users` antes del `INSERT`, así que se puede reaplicar sin generar
   duplicados.

Variables de entorno opcionales para los dos scripts (los defaults coinciden con
los del Postgres compartido por defecto):

```bash
PGHOST=postgres.local       # NodePort del Postgres del namespace `infra`
PGPORT=15432
PGUSER=appuser
PGPASSWORD=<POSTGRES_PASSWORD>     # el del script 03-setup-postgres.sh
PROJECT_DB=l1_copilot       # solo en setup; el seed usa PGDATABASE
```

Verificación:

```bash
kubectl exec -n infra deploy/postgres -- psql -U appuser -d l1_copilot \
  -c "SELECT id, description, status FROM orders WHERE user_id='u-001';"
# id  | description                   | status
# ----+-------------------------------+-------------
# 123 | Portátil Lenovo ThinkPad X1   | IN_DELIVERY
# 456 | Ratón inalámbrico Logitech    | PAID
# 789 | Monitor 27" Dell              | DELIVERED
```

✅ **Listo cuando:** registry responde el catálogo, Postgres devuelve la versión y la
BD `l1_copilot` muestra los pedidos del seed (#123 IN_DELIVERY, #456 PAID, #789 DELIVERED).

## Mantenimiento

```bash
# Reaplicar el seed (idempotente: TRUNCATE + INSERT en el .sql)
bash l1-copilot/scripts/seed-l1-copilot-db.sh

# Backup
kubectl exec -n infra deploy/postgres -- pg_dump -U appuser l1_copilot > backup.sql

# Restore
cat backup.sql | kubectl exec -i -n infra deploy/postgres -- psql -U appuser -d l1_copilot

# Borrar la BD del proyecto (deja appdb y el resto intactos)
kubectl exec -n infra deploy/postgres -- psql -U appuser -d postgres \
  -c "DROP DATABASE l1_copilot;"
```

## Troubleshooting

| Síntoma | Causa típica | Arreglo |
|---|---|---|
| `docker push localhost:30500/...` falla | NodePort no expuesto o daemon Docker sin registry inseguro | re-ejecutar `02-setup-registry.sh` (idempotente) |
| `setup-l1-copilot-db.sh` falla con "no such file" | no estás en la raíz del repo | `cd` a la raíz del repo (la que contiene `l1-copilot/`, `infra/`, `docker/`) |
| Backend: `password authentication failed` | el Secret `postgres-credentials` del namespace `l1-copilot` no coincide con `appuser/<POSTGRES_PASSWORD>` | regenerar el Secret (guía 07) |
| Seed cargado dos veces (duplicados) | re-ejecutaste `seed-l1-copilot-db.sh` y el SQL no incluye `TRUNCATE` | `TRUNCATE` está en `data-postgresql.sql`; revisar |
| Pod postgres `CrashLoopBackOff` | PVC corrupto tras parada brusca | borrar PVC: `kubectl delete pvc postgres-pvc -n infra` (pierdes datos) y re-ejecutar `03-setup-postgres.sh` |
