# Infraestructura Local — Documentación

> Documento vivo. Se actualiza conforme se añaden componentes.

---

## Stack objetivo

| Capa | Componente | Estado |
|------|-----------|--------|
| Orquestación | Rancher Desktop (k3s) | ✅ Instalado |
| Ingress | Traefik (incluido en k3s) | ✅ Instalado |
| Package manager | Helm (incluido en Rancher Desktop) | ✅ Instalado |
| Registry | `https://registry.local` vía Traefik (443) | ✅ Instalado |
| Base de datos relacional | PostgreSQL 16 Alpine (namespace `infra`, compartida) | ✅ Instalado |
| Base de datos vectorial | Weaviate 1.27 (namespace `infra`, compartida) | 🆕 `06-setup-weaviate.sh` |
| Observabilidad (logs) | Loki + Promtail + Grafana (namespace `observability`) | 🆕 `07-setup-observability.sh` |
| Wiki self-hosted | Wiki.js (namespace `wiki`, fuente RAG adicional de AutoOps) | 🆕 `08-setup-wikijs.sh` |
| Observabilidad (trazas LLM) | Langfuse v4 + datastores propios (namespace `langfuse`) | 🆕 `09-setup-langfuse.sh` |
| Apps back/front | Chart `generic-app` + `deploy.sh --project <p>` | ✅ l1-copilot · 🆕 autoops |

> **Criterio de recursos compartidos:** una sola instancia por motor (Postgres y
> Weaviate) en el namespace `infra`; cada proyecto crea su BD/clase. El stack de
> logs es cluster-wide en `observability` (recoge todos los namespaces). El
> despliegue de apps es **genérico por proyecto** (`deploy.sh --project autoops|l1-copilot`),
> con descriptores en `infra/projects/<project>.env`.

---

## Arranque y parada bajo demanda (`scripts/stack/`)

Todo el stack del portfolio queda **aparcado** por defecto con Rancher Desktop y el plano de control de k3s en marcha, y se
arranca cuando hace falta. El **registry está siempre encendido** (decidido el 2026-12-14): lo usan los dos stacks (este y la
imagen del juez de `ai-lab`) y ningún script de parada lo aparca.
Cada `.bat` (doble clic) lanza el `.ps1` del mismo nombre y deja la ventana abierta; la lógica
común está en `common.ps1`.

| Lanzador | Qué hace |
|---|---|
| `start-portfolio.bat` | Arranca Rancher Desktop si está parado (`rdctl start` sin flags: usa la configuración guardada) y espera al nodo Ready; levanta el registry y espera a `https://registry.local/v2/_catalog`; después el portfolio por etapas, esperando a cada una: cert-manager → bases de datos (Postgres de `infra`, Postgres/Redis/S3 de Langfuse) → Weaviate + reranker → ClickHouse + Keeper → operador de ClickHouse → Langfuse web/worker → Loki/Grafana/Promtail → Wiki.js → apps (AutoOps, L1 Copilot). Termina con una tabla de grupos Ready y las URLs con su health |
| `stop-portfolio.bat` | El orden inverso: apps primero, el operador de ClickHouse antes que sus StatefulSets (si no, los vuelve a escalar), cert-manager al final. El registry no se toca |
| `start-registry.bat` | Solo Rancher + registry (por ejemplo, para un `deploy.sh` sin levantar el resto). `ai-lab` llama a su `.ps1` desde `start-ai-lab` e `install.ps1` |
| `stop-registry.ps1` | **Solo mantenimiento manual** (sin `.bat`, ningún lanzador lo llama): `pwsh scripts\stack\stop-registry.ps1`; avisa y no hace nada si hay pods del portfolio o de `ai-lab` corriendo, salvo `-Force`. Lo vuelve a levantar cualquier `start-*` |
| `status.bat` | Estado de Rancher, registry, cada grupo (Running/Parked) con la memoria de sus pods, los otros stacks (`ai-lab`) solo como información, memoria del nodo y de la VM |
| `stop-all.bat` | Pide confirmación (y/N), aparca el portfolio y apaga Rancher Desktop (`rdctl shutdown`); el registry vuelve solo al arrancar Rancher (sigue a 1 réplica) |

- **Aparcado** = Deployments y StatefulSets a 0 réplicas, Promtail (DaemonSet) con un `nodeSelector`
  imposible y CronJobs suspendidos. Las réplicas originales se guardan en la anotación
  `parking/replicas` de cada workload; el arranque las restaura y la quita. Nunca se borran PVCs
  (tampoco `registry-data`), PVs, Secrets ni releases de Helm: los datos se conservan. Los scripts
  son idempotentes.
- Los workloads se descubren del cluster, salvo los namespaces de `$ExcludedNamespaces` en
  `common.ps1`: los del sistema (`kube-system`, `kube-public`, `kube-node-lease`), `registry` (se
  gestiona aparte) y los de otros stacks (`$OtherStackNamespaces`: `ai-lab`, con sus propios
  lanzadores en `ai-lab/scripts/` (`start-ai-lab`, `stop-ai-lab`, `status-ai-lab`); ai-lab ya no tiene Docker Compose). Los lanzadores del portfolio nunca arrancan ni aparcan
  `ai-lab`; `status` lo muestra como otro stack. El registry es lo único compartido y está
  siempre encendido: los `start-*` de las dos pilas lo levantan si alguien lo paró a mano y esperan a que responda; los `stop-*` no lo tocan. Uno nuevo en un namespace desconocido cae en el
  grupo `other`, antes de las apps. Los pods de ClickHouse/Keeper
  solo pasan a Ready cuando el operador marca su readiness gate: se esperan junto al operador.
- **Memoria** (medida en `status`): con todo en marcha la VM usa ~6-7 GiB (los pods llegan a
  ~7,5 GiB según `kubectl top` tras horas de uso; los mayores son Langfuse, Weaviate + reranker,
  ClickHouse y las apps); aparcado baja a ~2,5 GiB (k3s, Traefik, kube-system). La VM tiene
  ~23 GiB (el PC, 47,5 GB): todos los stacks a la vez caben. Los reinicios de pods observados son
  reinicios de toda la VM (compactaciones de `limpiar-maquina.ps1`), no OOM (`ai-lab/docs/gotchas.md`).
- **`stop-all`** libera toda la memoria de la VM de Rancher Desktop: también se paran
  cualquier contenedor Docker y los pods de `ai-lab` que estén en marcha, que no se aparcan. Al volver a arrancar Rancher, todo sigue aparcado
  hasta `start-portfolio`.
- Un `helm upgrade` o `deploy.sh` sobre un release aparcado lo vuelve a escalar: arrancar antes con
  `start-portfolio` (o al menos `start-registry` para empujar imágenes).

---

## Componentes instalados

### 1. Rancher Desktop

- **Versión**: última estable
- **Kubernetes**: k3s
- **Runtime de contenedores**: dockerd (compatibilidad Docker CLI)
- **Ingress**: Traefik (incluido)
- **Script**: `scripts/01-install-rancher-desktop.ps1` (PowerShell nativo, vía winget — preferido,
  evita depender de WSL2) o `scripts/01-install-rancher-desktop.sh` (mismo winget, pero invocado
  desde WSL2; solo para este paso puntual, antes de que exista Git Bash con docker/kubectl en el PATH)
- **Estado**: ✅ Instalado (k3s v1.35.5, CE: moby)

### 3. PostgreSQL 16 (Alpine)

- **Imagen**: `postgres:16-alpine` (~80 MB, la más ligera para POC con SQL completo)
- **Namespace**: `infra`
- **Versión instalada**: PostgreSQL 16.14 on x86_64-pc-linux-musl (Alpine)
- **Persistencia**: PersistentVolumeClaim `postgres-pvc` de 1 Gi
- **Recursos**: 100 m CPU / 128 Mi RAM (requests) · 500 m CPU / 512 Mi RAM (limits)
- **Script**: `scripts/03-setup-postgres.sh`
- **Estado**: ✅ Instalado y verificado (2026-06-12)

#### Credenciales

| Parámetro | Valor |
|-----------|-------|
| Base de datos | `appdb` |
| Usuario | `appuser` (superusuario: solo para administrar) |
| Contraseña | `<POSTGRES_PASSWORD>` |
| Puerto interno | `5432` |
| Puerto externo (NodePort) | `15432` |

> ⚠️ Las credenciales se almacenan en el Secret `postgres-credentials` del namespace `infra`.  
> Ninguna aplicación usa este usuario: cada proyecto tiene un rol dueño solo de su BD, creado por `scripts/setup-project-db.sh`.  
> En producción rotar la contraseña y usar un gestor de secretos (Vault, Sealed Secrets, etc.).

#### Cadenas de conexión

| Contexto | Cuándo usarla |
|----------|---------------|
| **Interna (en-cluster)** | App desplegada dentro de Kubernetes (Spring Boot en un pod, otro microservicio, etc.) |
| **Externa (local/host)** | Desarrollo local, DBeaver, pruebas desde tu máquina o WSL |

**🔵 Interna — para apps dentro de Kubernetes**

```
# JDBC (application.properties / application.yml)
spring.datasource.url=jdbc:postgresql://postgres.infra.svc.cluster.local:5432/appdb
spring.datasource.username=appuser
spring.datasource.password=<POSTGRES_PASSWORD>

# psql desde dentro de un pod
psql -h postgres.infra.svc.cluster.local -p 5432 -U appuser -d appdb
```

> El hostname `postgres.infra.svc.cluster.local` solo resuelve dentro del clúster.  
> Formato: `<service>.<namespace>.svc.cluster.local`

---

**🟢 Externa — para desarrollo local (host / WSL)**

Rancher Desktop solo hace bridge automático a `localhost` de Windows para el **rango NodePort (30000-32767)**. No es posible usar puertos arbitrarios (ej. 5432, 54321) sin un proceso adicional.

La URL externa definitiva es:

```
postgres.local:15432
```

`postgres.local` resuelve a `127.0.0.1` vía fichero hosts de Windows (ya configurado).  
`15432` es el NodePort de k3s (rango ampliado a 10000-19999 en `/etc/rancher/k3s/config.yaml`).  
No requiere ningún proceso adicional.

```properties
# application.properties (perfil local)
spring.datasource.url=jdbc:postgresql://postgres.local:15432/appdb
spring.datasource.username=appuser
spring.datasource.password=<POSTGRES_PASSWORD>
spring.datasource.driver-class-name=org.postgresql.Driver

# psql desde el host o WSL
psql -h postgres.local -p 15432 -U appuser -d appdb
```

> Conexión validada: `TcpTestSucceeded: True` a `postgres.local:15432` desde Windows (2026-06-12).  
> Si hay que rehacerlo: ejecutar `infra/scripts/add-postgres-host.ps1` como Administrador.

> ⚠️ Tras reiniciar Rancher Desktop, el kubeconfig de Ubuntu WSL se desincroniza.  
> Refrescarlo con: `cp /mnt/c/Users/<usuario>/.kube/config ~/.kube/config`

> El NodePort `30532` está expuesto por k3s en `localhost` de la máquina Windows / WSL.

#### Prueba de conexión realizada

```sql
-- Ejecutado el 2026-06-12 con kubectl exec en el pod postgres-*
\conninfo
-- You are connected to database "appdb" as user "appuser" via socket...

SELECT version();
-- PostgreSQL 16.14 on x86_64-pc-linux-musl, compiled by gcc (Alpine 15.2.0) 15.2.0, 64-bit

CREATE TABLE healthcheck (id SERIAL PRIMARY KEY, ts TIMESTAMPTZ DEFAULT now(), note TEXT);
INSERT INTO healthcheck(note) VALUES ('setup ok');
SELECT * FROM healthcheck;
-- 1 | 2026-06-12 17:55:52.799964+00 | setup ok
```

#### Comandos útiles

```bash
# Ver el pod
kubectl get pods -n infra

# Ver logs
kubectl logs -n infra deployment/postgres

# Abrir consola psql dentro del pod
kubectl exec -it -n infra deployment/postgres -- psql -U appuser -d appdb

# Ver credenciales del Secret
kubectl get secret postgres-credentials -n infra -o jsonpath='{.data}' | base64 -d
```

---

### 4. Registry local

- **Imagen**: `registry:2`
- **Namespace**: `registry`
- **Hostname canónico**: `registry.local` (sin puerto — vía Traefik). Es el nombre que usan `infra/projects/*.env`, los `values-*.yaml` y `reranker.yaml` para push y pull.
- **Endpoints reales**:
  - `https://registry.local` (Traefik entrypoint `websecure`, 443, certificado autofirmado por defecto de Traefik): **el que se usa**.
  - `localhost:30500` (NodePort directo del Service, HTTP plano): alternativa; Docker trata `127.0.0.0/8` como inseguro sin configurar nada.
  - `http://registry.local` responde **404**: la IngressRoute lleva `tls`, así que solo casa con HTTPS. No se usa en ningún script.
- **Almacenamiento**: PVC `registry-data` (10 Gi, StorageClass `local-path`), en `/var/lib/rancher/k3s/storage` del disco de datos de Rancher Desktop. Hasta 2026-12-11 era un `hostPath` en `/tmp/registry-data` del disco raíz de la distro.
- **Imágenes**: solo las propias (apps, `horizon-reranker` y, desde el 2026-12-14, `judge-zeroshot`, el juez de `ai-lab`, con la misma política: tag semver que no se reescribe; su tag vive en `ai-lab/judge/k8s/judge-zeroshot.yaml` y lo construye y empuja `ai-lab` solo si falta en el registry y en el nodo); las de terceros se bajan de su registro de origen. Retención: las 5 versiones más altas por repositorio (ver *Persistencia y limpieza*).
- **Scripts**:
  - `scripts/02-setup-registry.sh` — PVC + Deployment (`strategy: Recreate`, el volumen es RWO) + Service NodePort
  - `scripts/05-setup-registry-ingress.sh` — IngressRoute Traefik, hosts de la distro, daemon.json, k3s registries.yaml
- **Estado**: ✅ Instalado y verificado (2026-12-11: push y pull por `registry.local`, pull de kubelet, migración a PVC con los mismos repositorios, tags y digests)

#### Cómo lo usa Docker (host) y k3s (cluster)

Rancher Desktop corre con el motor **moby** y k3s usa ese mismo dockerd como runtime (`docker://`, cri-dockerd): kubelet tira de las imágenes con la configuración de dockerd y ve su almacén de imágenes. Por eso un pod con `IfNotPresent` usa la imagen que ya esté en moby aunque no se haya subido al registry.

| Componente | Fichero | Contenido relevante |
|-----------|--------|--------------------|
| Docker daemon (Rancher) | `/etc/docker/daemon.json` (dentro de la WSL `rancher-desktop`) | `"insecure-registries": ["registry.local"]`: prueba HTTPS primero y acepta el certificado autofirmado |
| k3s containerd | `/etc/rancher/k3s/registries.yaml` | endpoint `https://registry.local` y `tls.insecure_skip_verify: true`. **Solo se lee con el motor containerd**; con moby no interviene |
| Resolución DNS (host Windows) | `C:\Windows\System32\drivers\etc\hosts` | `127.0.0.1 registry.local` |
| Resolución DNS (distro) | `/etc/hosts` dentro de la WSL `rancher-desktop` | `127.0.0.1 registry.local` |
| Routing en Traefik | `IngressRoute registry/registry` | `Host(registry.local)` → svc `registry:5000`, entrypoint `websecure`, `tls: {}` |

> ⚠️ **Persistencia tras reset de Rancher Desktop**: `daemon.json`, `registries.yaml` y `/etc/hosts` viven dentro de la WSL `rancher-desktop` y se regeneran si haces *Reset Kubernetes* o *Factory Reset*. Vuelve a ejecutar `scripts/05-setup-registry-ingress.sh`.

#### Persistencia y limpieza

El PVC sobrevive a reinicios del pod, de k3s y de Rancher Desktop, y a que se regenere la distro `rancher-desktop`, porque `/var/lib` está en el disco de datos y no en el raíz. **No** sobrevive a perder ese disco o el estado de k3s: *Factory Reset*, desinstalar Rancher Desktop, *Reset Kubernetes* (rehace k3s; cuenta con perder los PVC) o `kubectl delete pvc registry-data` (la StorageClass `local-path` tiene `reclaimPolicy: Delete`, borra los datos). No hay copia de seguridad, a propósito (el disco no da para ello): tras cualquiera de esos casos las imágenes se reconstruyen desde su código fuente (las de las apps, con `deploy.sh --no-bump`).

Retención: el script de mantenimiento del PC (`limpiar-maquina.ps1 -Docker`, fuera de este repo) deja las 5 versiones más altas de cada repositorio (orden semver, no de subida), nunca borra un tag desplegado en el clúster ni uno que no sea semver, y después ejecuta `registry garbage-collect` y reinicia el registry para que el disco se libere de verdad. Si alguien lo paró a mano, lo arranca solo para la limpieza y lo vuelve a dejar parado; si estaba encendido (lo normal), lo deja encendido. Sin `-Apply` solo lista lo que borraría. Documentación del script: `README.md` en su carpeta (`MIO\proyectos\mantenimiento-pc`).

> ⛔ **Nunca** `registry garbage-collect --delete-untagged`. El 2026-12-11 dejó imágenes sin capas y se perdieron tags. La limpieza de arriba ejecuta `garbage-collect` sin esa opción.

#### Docker: caché de build e imágenes

Medido el 2026-12-12 en la VM (`docker system df -v`, almacén de imágenes de containerd): todas las imágenes que necesitan a la vez **todos** los stacks, aunque estén aparcados a 0 réplicas, ocupan **27,9 GB** sin contar dos veces las capas compartidas. Es prácticamente todo el almacén (38 imágenes, 27,89 GB, nada sobrante).

| Stack | Imágenes | GB |
|---|---|---|
| `ai-lab` (Ollama 8,6, LiteLLM 3,8, judge 3,0, Postgres 0,4) | 4 | 15,8 |
| `langfuse` | 7 | 5,0 |
| `infra` (Weaviate, el reranker de entonces 2,3, Postgres; el actual ocupa 1,0) | 3 | 2,9 |
| `kube-system`, `cert-manager`, `clickhouse-operator`, sistema Rancher | 13 | 1,5 |
| `observability`, `wiki`, `autoops`, `l1-copilot`, `registry` | 11 | 3,0 |

(Una imagen que usan dos stacks cuenta en los dos; el total no.)

- **No evictable**: esas imágenes. Si se borran, cambiar de un stack a otro obliga a volver a descargarlas (o, en las de `registry.local`, a descargarlas del registry; `registry.local/judge-zeroshot:1.0.0` la reconstruye y empuja `start-ai-lab` solo si falta también del registry). `limpiar-maquina.ps1` (fuera del repo) nunca las borra: conserva todo lo que declara la spec de los workloads, también a 0 réplicas.
- **Evictable**: la caché de build de BuildKit, imágenes sin tag, bases de build viejas, tags sustituidos y contenedores parados fuera de Kubernetes.
- **Límite de la caché de build: se ajusta solo** (35 GB el 2026-12-12): total de esas imágenes x1,25, redondeado hacia arriba a múltiplos de 5 GB, entre 10 y 50 GB. Ese límite solo poda la caché de build; **nunca borra imágenes de contenedores** ni las que usan los pods.
- **Mecanismo**: el cálculo necesita dockerd y la API de Kubernetes, que no están listos cuando corre el provisioning. Por eso lo hace [`rancher/set-builder-cache-limit.ps1`](rancher/set-builder-cache-limit.ps1), que llaman `scripts/stack/start-portfolio.ps1` y `ai-lab/scripts/start-ai-lab.ps1` al arrancar: lee las imágenes de todos los Deployments, StatefulSets, DaemonSets, CronJobs, Jobs y pods, también a 0 réplicas (así entra el juez de ai-lab, `registry.local/judge-zeroshot:1.0.0`, aunque esté aparcado), más `registry:2` y las de sistema de Rancher; suma el almacén de imágenes menos lo exclusivo de las demás (las capas compartidas cuentan una vez); escribe el límite en `/var/lib/docker-builder-keep-storage` (disco de datos de la VM, sobrevive a reinicios) y en `daemon.json`. `docker-builder-gc.start` lee ese fichero en cada arranque de Rancher Desktop (35 GB si no existe) y lo aplica antes de que arranque dockerd, que es cuando cuenta.
- **Caché del cálculo**: medido el 2026-12-12, el cálculo completo tardaba ~11 s por arranque (3 ejecuciones: 11,1 / 11,5 / 10,9 s; lo caro eran ~35 `docker image inspect` sueltos y los dos `docker system df`). Ahora resuelve los IDs con un solo `docker images` y guarda en `/var/lib/docker-builder-keep-storage.state` (VM, disco de datos) el hash del conjunto de IDs de imagen necesarios, la fecha y los GB. Se recalcula como mucho una vez al mes: si el conjunto no ha cambiado **y** el resultado tiene menos de 30 días, reutiliza el límite sin tocar nada (~4,8 s contando el arranque de `pwsh`); si no, recalcula (~8 s). `-Force` recalcula siempre; un *Factory Reset* borra el estado y fuerza el recálculo.
- **Disco de la VM**: imágenes (~28 GB) + caché de build (hasta 35 GB) + PVCs (modelos de Ollama ~3,4 GB, registry, bases de datos) ≈ 70 GB en el peor caso. El disco de datos de la VM tiene 1 TB virtual y ocupa 33,7 GB; el `ext4.vhdx` vive en C: (48 GB en disco; C: tenía 77 GB libres). Crece hasta lo usado y no vuelve a encoger sin `limpiar-maquina.ps1 -Docker -Apply` (compacta el vhdx).

#### Configuración del lado de Rancher Desktop (fuera del repo)

Dos scripts en `%LOCALAPPDATA%\rancher-desktop\provisioning\` que Rancher Desktop ejecuta dentro de la VM en cada arranque, antes de sus servicios (los `*.start`, en orden léxico). Copia versionada e instrucciones en [`rancher/provisioning/`](rancher/provisioning/README.md). Este repo es el origen y [`rancher/install-provisioning.ps1`](rancher/install-provisioning.ps1) el único instalador: copia solo los que faltan o difieren (con fin de línea LF) y es idempotente; `-Check` solo informa. Son ficheros estáticos: la instalación es un **paso manual de una sola vez** (`pwsh infra\rancher\install-provisioning.ps1`), que se repite solo si se reinstala Rancher Desktop, se cambia de PC o se modifica un `*.start` en este repo. Nada lo comprueba en cada ejecución (`limpiar-maquina.ps1` ya no lo llama).

| Fichero | Qué hace | Por qué |
|---|---|---|
| `docker-builder-gc.start` | Lee el límite de `/var/lib/docker-builder-keep-storage` (35 GB si no existe) y lo pone en `defaultKeepStorage` de `/etc/docker/daemon.json`; si no hay clave `builder`, inserta `"builder": {"gc": {"enabled": true, "defaultKeepStorage": "<límite>"}}` al principio del objeto | Limita la caché de BuildKit al tamaño de las imágenes de todos los stacks con margen (cálculo y mecanismo en *Docker: caché de build e imágenes*). `05-setup-registry-ingress.sh` escribe la misma clave al regenerar `daemon.json` |
| `registry-hosts.start` | Si `/etc/hosts` no contiene `registry.local`, añade `127.0.0.1 registry.local` | Rancher Desktop regenera `/etc/hosts` de la VM en cada arranque (`generateHosts = false` en `/etc/wsl.conf`: lo reescribe con el `/etc/hosts` de la distro `rancher-desktop-data`, vacío, más su bloque `host.rancher-desktop.internal`, antes de ejecutar estos scripts), así que la línea que añade `05-setup-registry-ingress.sh` no sobrevive a un reinicio |

Estado: **verificado en arranque en frío** (`rdctl shutdown` y apertura normal, sin elevar) el 2026-12-11 y el 2026-12-12. El 2026-12-12, con `40GB` escrito a propósito en `/var/lib/docker-builder-keep-storage`, el `daemon.json` regenerado salió con `defaultKeepStorage: 40GB` (luego se devolvió a 35 GB) y `/etc/hosts`, reescrito en el arranque, volvió a tener `registry.local`. Sin verificar tras un *Factory Reset*.

#### Comandos de prueba

```bash
# Catálogo y tags
curl -sk https://registry.local/v2/_catalog
curl -sk https://registry.local/v2/l1-copilot-backend/tags/list

# Push manual
docker tag hello-world:latest registry.local/hello-world:test
docker push registry.local/hello-world:test
```

---

### 5. Weaviate (base vectorial compartida)

- **Imagen**: `cr.weaviate.io/semitechnologies/weaviate:1.27.0`
- **Namespace**: `infra` (mismo criterio que Postgres: una instancia para todo el portfolio)
- **Persistencia**: PVC `weaviate-data` de 5 Gi
- **Sin vectorizador** (`DEFAULT_VECTORIZER_MODULE=none`): cada app trae sus vectores. AutoOps los calcula con Gemini `gemini-embedding-2` (la dimensión la fija el modelo).
- **Sin auth** (`AUTHENTICATION_ANONYMOUS_ENABLED=true`) — solo local.
- **Manifiesto**: `components/weaviate/weaviate.yaml` · **Script**: `scripts/06-setup-weaviate.sh`
- **DNS interno**: `weaviate.infra.svc.cluster.local` (HTTP `8080`, gRPC `50051`)
- **Reranker**: `components/reranker/reranker.yaml` (Service `reranker:8080`), imagen propia `registry.local/horizon-reranker:1.0.1` (FastAPI y ONNX Runtime, sin librerías de GPU, con el modelo `Horizon-Labs/multilingual-reranker-small` a una revisión fija dentro; tag semver). Receta en la misma carpeta: la versión se cambia solo en `reranker.yaml` y los scripts la leen de ahí; `build.ps1 -Push` construye en moby y hace push a `https://registry.local`; `test.sh` compara las puntuaciones con `cases.json` y comprueba que rechaza peticiones con la cola llena. La imagen **tiene que estar en el registry**: si falta, `06-setup-weaviate.sh` avisa y el pod queda en `ImagePullBackOff` en una instalación nueva; mientras, AutoOps ordena con Gemini. Detalles en [`autoops/docs/infraestructura/03-weaviate.md`](../autoops/docs/infraestructura/03-weaviate.md#3-reranking).
- **Modelo de uso**: cada proyecto crea **su propia clase** (no se comparte el índice). AutoOps → `AutoopsDocChunk` (la crea la app al arrancar, `WeaviateGateway`).

```bash
bash infra/scripts/06-setup-weaviate.sh
# Debug desde el host:
kubectl port-forward svc/weaviate 8088:8080 -n infra
# http://localhost:8088/v1/schema
```

---

### 6. Observabilidad — logs (Loki + Promtail + Grafana)

- **Chart**: `grafana/loki-stack` · **Namespace**: `observability`
- **Componentes**: Loki (almacén), Promtail (DaemonSet, recoge logs de **todos** los namespaces), Grafana (UI + datasource Loki preconfigurado).
- **Values**: `observability/loki-stack-values.yaml` · **Script**: `scripts/07-setup-observability.sh`
- **Acceso**: `http://grafana.local` (admin / `GRAFANA_ADMIN_PASSWORD`), ingress Traefik en `observability/grafana-ingress.yaml`.
- **Retención**: 7 días (entorno local).

```bash
bash infra/scripts/07-setup-observability.sh
# Resolver el host (Admin, una vez):
#   infra/scripts/add-host.ps1 -Hostname grafana.local
# En Grafana → Explore → Loki:  {namespace="autoops"} |= "ERROR"
```

> **Presupuesto de RAM** (Rancher Desktop ≥ 6 GB): Postgres ~0,3 GB · Weaviate ~0,5 GB · Loki+Promtail+Grafana ~0,6 GB · cada app Spring ~0,6 GB · Traefik ~0,1 GB. Por eso se eligió Loki/Grafana en vez de ELK (Elasticsearch solo pediría 1-2 GB de heap).

---

### 7. Wiki.js (wiki self-hosted, fuente RAG adicional)

- **Imagen**: `requarks/wiki:2` (Node.js, AGPL-3.0)
- **Namespace**: `wiki` (proyecto propio, no `infra`: no es un backing service que otros consuman programáticamente)
- **BD**: `wiki`, dentro del Postgres compartido del namespace `infra`, con su propio rol `wiki` (`WIKI_DB_USER`/`WIKI_DB_PASSWORD`, Secret `wiki-db`) — sin PVC propio, sin esquema manual: Wiki.js migra el suyo al arrancar.
- **Instalación**: NO usa `deploy.sh` (pensado para build+push propio + backend/frontend); usa el chart `generic-app` directamente vía Helm, con un script dedicado:
  ```bash
  bash wiki/scripts/setup-wiki-db.sh      # crea la BD vacía y su rol
  bash infra/scripts/08-setup-wikijs.sh   # namespace + secret + helm upgrade --install
  infra/scripts/add-wiki-host.ps1         # (Admin) hosts: wiki.local
  ```
- **Values**: `values-wikijs.yaml` · **DNS interno**: `wikijs-generic-app.wiki.svc.cluster.local:3000` · **Acceso**: `http://wiki.local`
- **Por qué existe**: sustituye al stub `ConfluenceSource` del backend de AutoOps (`autoops/backend/.../rag/source/`) — el RAG ingesta páginas de Wiki.js vía su API GraphQL (`WikiJsSource`), además del repo Git. El contenido de las páginas se versiona como backup en `wiki/content/*.txt` (no `.md`, para que `GitHubMarkdownSource` no lo re-ingeste) y se publica con `wiki/scripts/seed-wiki-content.sh`.

### 8. Langfuse (trazas de LLM, autoalojado)

- **Chart**: `langfuse/langfuse` **2.2.6** (repo `https://langfuse.github.io/langfuse-k8s`) · **App**: Langfuse **4.83.0** (versiones fijadas en `09-setup-langfuse.sh` y en los values).
- **Namespace**: `langfuse` (propio). El chart despliega todos sus datastores: Postgres 18, ClickHouse + Keeper (vía operador), Valkey (Redis) y SeaweedFS (S3). **No** usa el Postgres compartido de `infra`.
- **Requisitos previos del clúster** (los instala el script una vez, de forma idempotente): `cert-manager` v1.20.2 (ns `cert-manager`) y `clickhouse-operator` 0.0.8 (ns `clickhouse-operator`). Necesitan Kubernetes >= 1.28 y Helm >= 3.17.
- **Values**: `components/langfuse/langfuse-values.yaml` (recursos y PVCs recortados para local) · **Ingress**: `components/langfuse/langfuse-ingress.yaml` · **Script**: `scripts/09-setup-langfuse.sh`
- **Acceso**: `http://langfuse.local` (Traefik, entrypoint `web`).
- **Integración con los backends**: `infra/LANGFUSE-INTEGRATION.md` (en inglés).

```bash
bash infra/scripts/09-setup-langfuse.sh
# Resolver el host (Admin, una vez):
#   infra/scripts/add-host.ps1 -Hostname langfuse.local
# Depurar desde el host:
kubectl port-forward svc/langfuse-web 3000:3000 -n langfuse   # http://localhost:3000
```

#### Endpoints para las aplicaciones

| Qué | Valor |
|-----|-------|
| UI | `http://langfuse.local` |
| Host interno (in-cluster) | `langfuse-web.langfuse.svc.cluster.local:3000` |
| Ingesta OTLP (HTTP/protobuf) | `http://langfuse-web.langfuse.svc.cluster.local:3000/api/public/otel` (p. ej. `/v1/traces`) |
| Auth OTLP | `Authorization: Basic base64(<public key>:<secret key>)` del proyecto; sin credenciales responde 401 |
| Scores (escritura) | `POST /api/public/ingestion` con eventos `score-create` (el cuerpo necesita un `id`); `POST /api/public/scores` responde 404 en este modo `events_only` |
| Lecturas | `GET /api/public/v3/scores`, `GET /api/public/v2/observations` (las lecturas v1 responden 404) |

Los clientes deben forzar HTTP/1.1: el `HttpClient` del JDK envía `Upgrade: h2c` y Langfuse cierra la conexión.

#### Secretos y claves (`infra/.env.local`, no versionado)

El script las genera con `openssl rand` la primera vez y las **reutiliza** en las siguientes ejecuciones (regenerar `LANGFUSE_SALT` invalida las API keys; `LANGFUSE_ENCRYPTION_KEY`, los datos cifrados). Nunca se imprimen. Se cargan en el Secret `langfuse` del namespace por stdin.

| Variable | Uso |
|----------|-----|
| `LANGFUSE_NEXTAUTH_SECRET`, `LANGFUSE_SALT`, `LANGFUSE_ENCRYPTION_KEY` | secretos propios de Langfuse |
| `LANGFUSE_POSTGRES_PASSWORD`, `LANGFUSE_CLICKHOUSE_PASSWORD`, `LANGFUSE_REDIS_PASSWORD`, `LANGFUSE_S3_PASSWORD` | datastores incluidos |
| `LANGFUSE_ADMIN_PASSWORD` | login de la UI: `admin@langfuse.local` |
| `LANGFUSE_AUTOOPS_PUBLIC_KEY` / `LANGFUSE_AUTOOPS_SECRET_KEY` | claves del proyecto **autoops** (se siembran automáticamente) |
| `LANGFUSE_L1COPILOT_PUBLIC_KEY` / `LANGFUSE_L1COPILOT_SECRET_KEY` | claves del proyecto **l1-copilot** (**manual**, ver abajo) |

Son los nombres que consumen `infra/projects/<p>.env` y `deploy.sh`.

#### Proyectos: uno sembrado, otro manual

Langfuse admite inicialización headless (`LANGFUSE_INIT_*`), pero solo crea **una** organización, **un** proyecto y **un** usuario al arrancar (y respeta los existentes). El script siembra la organización `portfolio` con el proyecto `autoops` y las claves deterministas de `.env.local`. El proyecto `l1-copilot` se crea a mano, una sola vez:

1. Entrar en `http://langfuse.local` con `admin@langfuse.local` y `LANGFUSE_ADMIN_PASSWORD`.
2. Organización `Portfolio` → **New project** → nombre `l1-copilot`.
3. Ajustes del proyecto → **API Keys** → **Create new API key**.
4. Añadir `LANGFUSE_L1COPILOT_PUBLIC_KEY=pk-lf-…` y `LANGFUSE_L1COPILOT_SECRET_KEY=sk-lf-…` a `infra/.env.local` (la secret key solo se muestra al crearla).

> **Reset**: `helm uninstall langfuse -n langfuse` conserva los PVCs y los Secrets generados (`resource-policy: keep`); para un borrado total ejecuta además `kubectl delete pvc --all -n langfuse`. Tras un reset completo el proyecto manual se pierde: recréalo y actualiza sus claves.
>
> **Presupuesto de RAM**: ClickHouse (límite 2 Gi) y `langfuse-web` (límite 2 Gi; con 1 Gi se agota el heap de Node y el pod entra en CrashLoop) son lo que más pesa; Langfuse suma unos 5-6 Gi de límites. La primera instalación tarda ~15 min por las descargas de imágenes. En este PC (47,5 GB de RAM, VM de ~23 GiB) cabe junto al resto de stacks; en una máquina con menos memoria, revisa la de la VM antes de instalarlo junto al resto.

---

## Estructura del repositorio (monorepo)

```
<repo>/                         # un solo repo/rama con la plataforma + un dir por proyecto
├── pom.xml                     # agregador Maven (reactor): platform-commons, l1-copilot/backend, autoops/backend
├── platform-commons/           # librería sin Spring compartida por los dos backends (caché de respuestas LLM, reintentos, trazas Langfuse)
├── infra/                      # TODO lo cross-project (charts, scripts, manifests compartidos)
├── docker/                     # Dockerfiles genéricos (backend Java, frontend nginx) — compartidos
├── .run/                       # Run configs IntelliJ (prefijo por proyecto: «autoops · …»)
├── .github/                    # CI (backends, frontends, chart Helm, shellcheck) y Dependabot
├── scripts/                    # scripts generales: stack/ (lanzadores start/stop/status del stack y del registry),
│                               #   readme-media/ (capturas y GIFs del README), start/stop local, verify-in-docker.sh
├── wiki/                       # contenido y scripts de Wiki.js
├── docs/                       # imágenes y GIFs del README
├── README.md
├── autoops/                    # proyecto AutoOps MCP
│   ├── backend/  frontend/  docs/  corpus/
└── l1-copilot/                 # proyecto L1 Support Copilot
    ├── backend/  frontend/  docs/  scripts/
```

> Los descriptores `infra/projects/<p>.env` fijan el contexto de build de cada
> proyecto (`autoops/backend`, `l1-copilot/backend`…). Cambiar de layout = cambiar
> esa línea; `deploy.sh` no se toca. Como `platform-commons` queda fuera de ese contexto,
> `deploy.sh` lo pasa al `docker build` como contexto con nombre de BuildKit
> (`--build-context commons=platform-commons`) y `docker/backend.Dockerfile` lo instala antes
> de compilar el backend. En local, para compilar un backend a mano hay que instalarlo antes
> (`./mvnw -f ../../platform-commons/pom.xml install`) o construir el reactor desde la raíz.

### Contenido de `infra/`

```
infra/
├── INFRA.md                                # Este documento
├── LANGFUSE-INTEGRATION.md                 # Cómo los backends envían trazas y scores a Langfuse (en inglés)
├── projects/                               # Descriptores por proyecto (lo que varía)
│   ├── l1-copilot.env                      #   namespace, imágenes, secrets, rutas ingress
│   └── autoops.env
├── namespace-l1-copilot.yaml               # Namespace por proyecto (convención namespace-<p>.yaml)
├── namespace-autoops.yaml
├── namespace-wiki.yaml
├── rbac-autoops.yaml                       # RBAC read-only (convención rbac-<p>.yaml, opcional)
├── values-l1-copilot-backend.yaml          # Values Helm (convención values-<p>-<componente>.yaml)
├── values-l1-copilot-frontend.yaml
├── values-autoops-backend.yaml
├── values-autoops-frontend.yaml
├── values-wikijs.yaml                      # Wiki.js: un solo componente, imagen pública (no convención backend/frontend)
├── .env.local.example                      # Plantilla versionada (placeholders)
├── .env.local                              # Secretos locales reales, compartidos por TODOS los proyectos (no versionado)
├── .env.<p>.local                          # Override puntual de UN proyecto, opcional (no versionado)
├── charts/
│   └── generic-app/                        # Chart Helm reusable Deployment+Service+Ingress
├── components/
│   ├── weaviate/                           # Weaviate compartido (ns infra): weaviate.yaml
│   ├── reranker/                           # Cross-encoder de AutoOps (ns infra): reranker.yaml y la receta de su imagen
│   └── langfuse/
│       ├── langfuse-values.yaml            # Values del chart langfuse/langfuse (recursos recortados)
│       └── langfuse-ingress.yaml           # Ingress de Traefik para langfuse.local
├── rancher/
│   ├── provisioning/                       # Copia versionada de los *.start de Rancher Desktop (caché de build, hosts de la VM)
│   ├── install-provisioning.ps1            # Instala los *.start en Rancher Desktop si difieren (-Check: solo informa)
│   └── set-builder-cache-limit.ps1         # Calcula el límite de la caché de build (lo llaman los lanzadores de arranque)
├── observability/
│   ├── loki-stack-values.yaml              # Values del chart grafana/loki-stack
│   └── grafana-ingress.yaml                # Ingress Traefik grafana.local
└── scripts/
    ├── 01-install-rancher-desktop.ps1      # Rancher Desktop vía winget (preferido, sin WSL2)
    ├── 01-install-rancher-desktop.sh       # Idem, invocado desde WSL2
    ├── 02-setup-registry.sh                # Registry local en k3s (Deploy + Svc + PVC)
    ├── 03-setup-postgres.sh                # PostgreSQL 16 Alpine en namespace infra
    ├── 04-setup-postgres-ingress.sh        # Traefik TCP -> postgres.local:5432 (+ NodePort 15432)
    ├── 05-setup-registry-ingress.sh        # IngressRoute registry.local + daemon.json + k3s registries.yaml
    ├── 06-setup-weaviate.sh                # Weaviate compartido (ns infra)
    ├── 07-setup-observability.sh           # Loki + Promtail + Grafana (ns observability)
    ├── 08-setup-wikijs.sh                  # Wiki.js vía Helm directo (ns wiki, sin deploy.sh)
    ├── 09-setup-langfuse.sh                # Langfuse v4 + datastores propios vía Helm (ns langfuse)
    ├── deploy.sh                           # GENÉRICO: deploy.sh --project <p> --component <c>
    ├── test/deploy-guards.sh               # Pruebas de las guardas de deploy.sh, sin clúster
    ├── setup-app-ingress.sh                # GENÉRICO: ingress por proyecto (--project <p>)
    ├── ingest-autoops.sh                   # Dispara la ingesta de la documentación del repo (GitHub) en el RAG de AutoOps
    ├── run-sh-gitbash.cmd                  # Wrapper: lanza un .sh con Git Bash de Windows
    ├── create-secrets.ps1                  # Crea Secrets de K8s desde un .env (uso manual genérico)
    ├── add-host.ps1                        # (Admin) GENÉRICO: add-host.ps1 -Hostname <host>
    ├── add-copilot-host.ps1                # (Admin) hosts: l1-copilot.local
    ├── add-postgres-host.ps1               # (Admin) hosts: postgres.local
    ├── add-registry-host.ps1               # (Admin) hosts: registry.local
    └── add-wiki-host.ps1                   # (Admin) hosts: wiki.local
```

> Scripts propios de cada proyecto (monorepo):
> - `l1-copilot/scripts/setup-l1-copilot-db.sh` crea la BD `l1_copilot` vacía y su rol en el Postgres compartido (con `infra/scripts/setup-project-db.sh`); el backend migra el esquema al arrancar (Flyway).
> - `l1-copilot/scripts/seed-l1-copilot-db.sh` recarga sólo el seed (idempotente). Vía psql nativo de Windows.
> - `wiki/scripts/setup-wiki-db.sh` crea la BD `wiki` vacía y su rol (sin schema: lo migra Wiki.js al arrancar).
> - `wiki/scripts/seed-wiki-content.sh` publica/actualiza en Wiki.js las páginas versionadas en `wiki/content/*.txt`, vía la API GraphQL.
> - `scripts/start.sh` / `stop.sh` (raíz, `.bat` incluidos) — scripts generales de arranque local.

---

## Requisitos previos

- Windows 10/11 64-bit con WSL2 (Ubuntu)
- Al menos 8 GB de RAM recomendados (mínimo 4 GB)
- winget disponible

---

## Notas

- En Windows los `@SpringBootTest` pueden no arrancar en local (`Selector.open()` falla con "Unable to establish loopback connection"): ocurre solo en procesos hijos de Claude Desktop (app MSIX), que redirige las escrituras bajo `%USERPROFILE%\AppData\*`, de modo que el socket AF_UNIX que Java crea en `java.io.tmpdir` falla con EINVAL. Solución: variable de usuario `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\Users\<usuario>\.jdk-uds` (con la carpeta creada; solo la ven procesos nuevos). Alternativa: `./scripts/verify-in-docker.sh [autoops|l1-copilot|all]`.
- El registry está siempre encendido: un `deploy.sh` no necesita arrancar nada más. Si alguien lo paró a mano, `start-registry.bat` (o cualquier `start-*`) lo levanta.
- Traefik gestiona el ingress sin configuración adicional.
- Desde dentro del clúster, kubelet pulla `registry.local` a través de dockerd por HTTPS (resuelto por `/etc/hosts` de la WSL `rancher-desktop` y enrutado por Traefik a `svc/registry:5000`).

---

## Despliegue del L1 Support Copilot

### Routing `/api` → backend, `/` → frontend (mismo host)

El frontend Angular y el backend Spring Boot comparten host (`l1-copilot.local`). El reparto es por path:

| URL externa | Llega a | Cómo |
|------------|---------|------|
| `http://l1-copilot.local/` | Frontend nginx | Ingress `/` (pathType Prefix) → `l1-copilot-frontend-generic-app:80` |
| `http://l1-copilot.local/api/**` | Backend Spring | Ingress `/api` (pathType Prefix) → `l1-copilot-backend-generic-app:8080` |

El Ingress envía el path **sin reescribir**. El prefijo `/api` lo absorbe el backend vía `server.servlet.context-path: /api` en [`l1-copilot/backend/src/main/resources/application.yml`](../l1-copilot/backend/src/main/resources/application.yml). Por eso los `@RequestMapping` de los controllers no llevan `/api` (sería duplicado): `@RequestMapping("/copilot")` se sirve en `http://l1-copilot.local/api/copilot/...`. El actuator queda automáticamente en `/api/actuator/health` y las probes del Deployment ya apuntan ahí.

> Ventaja: ni Traefik necesita un middleware `StripPrefix`, ni el frontend tiene que reescribir URLs. Si algún día se moviera el back a otro host, basta con cambiar `context-path` o el Ingress, sin tocar código de controllers.

### Script genérico: `infra/scripts/deploy.sh --project <p>`

Un único script bash **genérico** orquesta el ciclo completo (namespace → RBAC → Secrets → docker build/push → helm upgrade --install) sobre el chart `infra/charts/generic-app`. Lo específico de cada proyecto vive en `infra/projects/<project>.env`; los nombres de values/namespace/rbac/.env se derivan **por convención** del nombre de proyecto.

**Versionado: fichero, tag de imagen y release siempre alineados**
- Cada componente usa **solo su propio fichero de versión**: `<p>/backend/pom.xml` (la `<version>` del proyecto, nunca la del `<parent>`) o `<p>/frontend/package.json`. El frontend nunca toma la versión del backend.
- **Por defecto cada despliegue sube el último número** en ese fichero (`1.6.7 → 1.6.8`), construye, etiqueta con esa versión, hace push y despliega con ella. Si el build falla, el fichero vuelve a la versión anterior.
- **Cambio grande**: `--major` sube el número del medio y pone a cero el último (`1.6.7 → 1.7.0`). El primer número solo se cambia a mano. El script nunca propone ni deduce la subida de los commits.
- **Un tag que ya está en el registry no se reconstruye** salvo con `--overwrite-tag` (con `IfNotPresent`, un tag reescrito no cambia los pods que ya lo tienen y deja tags mutables). La comprobación se hace antes de tocar el fichero o el clúster.
- Desplegar sin subir versión: `--skip-build` (despliega tal cual un tag que ya existe: el del fichero o `--tag`) o `--no-bump` (construye la versión actual del fichero solo si ese tag aún no está en el registry).
- La versión vive solo en `pom.xml` / `package.json` (y en el `package-lock.json`, que sigue al `package.json`). Los `values-<p>-*.yaml` no llevan `image.tag` y el chart no tiene `appVersion`: el chart exige `image.tag` y `deploy.sh` siempre lo pasa.
- `--tag` es explícito y solo para un componente; no se combina con `--component all` ni con `--major`. El antiguo `--bump` ya no existe.

```bash
# Desde la raíz del repo (Git Bash de Windows):

# Lo normal: último número de cada componente, cada uno con su versión
./infra/scripts/deploy.sh --project autoops --component all
./infra/scripts/deploy.sh --project autoops --component backend

# Cambio grande: número del medio (x.y.z → x.(y+1).0)
./infra/scripts/deploy.sh --project autoops --component backend --major

# Redesplegar sin versión nueva
./infra/scripts/deploy.sh --project autoops --component frontend --skip-build            # tag del fichero, ya en el registry
./infra/scripts/deploy.sh --project l1-copilot --component frontend --tag 1.0.2 --skip-build
./infra/scripts/deploy.sh --project autoops --component backend --no-bump               # solo si ese tag no existe

# Simulación: muestra el tag y renderiza el chart; no toca ficheros, no construye
./infra/scripts/deploy.sh --project autoops --component all --dry-run

# Limpieza
./infra/scripts/deploy.sh --project autoops --uninstall

# Ingress por proyecto (tras desplegar back+front):
./infra/scripts/setup-app-ingress.sh --project autoops      # http://autoops.local
```

Run configs equivalentes en IntelliJ (`.run/`), todas vía `run-sh-gitbash.cmd`:
- **autoops · Deploy Backend / Frontend / All** → `deploy.sh --project autoops --component …`
- **autoops · Setup Ingress** → `setup-app-ingress.sh --project autoops`
- **autoops · RAG ingestion** → `ingest-autoops.sh`
- **l1-copilot · Deploy Backend / Frontend** → `deploy.sh --project l1-copilot --component …`
- **infra · Setup Weaviate / Setup Observability** → `06-…` / `07-…`
- **autoops · Backend / Frontend** y **l1-copilot · Backend / Frontend / …** → run de desarrollo local (mvn/ng).
- **l1-copilot · Reset DB (seed)** → `l1-copilot/scripts/seed-l1-copilot-db.sh`

> Las run configs de despliegue no pasan flags, así que suben el último número: tras desplegar, el `pom.xml`/`package.json` modificado se commitea con el resto del cambio.
>
> **Trampa del tag fijo + `IfNotPresent`**: redesplegar con el **mismo** tag no repulea la imagen ni recrea el pod. Por eso el despliegue por defecto saca siempre un tag nuevo y `deploy.sh` se niega a reescribir uno existente sin `--overwrite-tag`.

Todas pasan por el wrapper `infra/scripts/run-sh-gitbash.cmd`, que invoca el `.sh` con el Git Bash de Windows (no WSL — necesitamos los .exe de Rancher Desktop y psql nativos). Detalles del wrapper:

- Intérprete del Run Config: `C:\Windows\System32\cmd.exe /c`.
- `run-sh-gitbash.cmd` busca `bash.exe` en rutas conocidas (Git for Windows o cmder), convierte `\` → `/` en los argumentos y ejecuta `bash -c "<script> <args>"`.
- Razón: IntelliJ Sh plugin teclea el comando en una terminal PowerShell por defecto. PowerShell no ejecuta `.sh`, y el path de `pwsh.exe` rompe por los espacios cuando IntelliJ aplica escaping Unix. `cmd.exe` no tiene espacios en su path y `cmd /c <wrapper>` evita el problema.

### Fuente de verdad única para Secrets (local + K8s)

Dos ficheros en `infra/` (más la plantilla versionada `.env.local.example`):

| Fichero | Commiteado | Contenido |
|---------|------------|-----------|
| `.env.local` | ❌ No (gitignored por patrón `.env.*`) | todos los secretos locales (`GEMINI_API_KEY`, `POSTGRES_*`, `L1_COPILOT_DB_*`, `WIKI_DB_*`, `GRAFANA_ADMIN_PASSWORD`, `GITHUB_TOKEN`, `WIKIJS_API_KEY`, `AUTOOPS_ADMIN_TOKEN`, `AUTOOPS_MCP_TOKEN`, `LANGFUSE_*`, `COPILOT_AUTH_TOKEN_SECRET`) — **una sola vez, compartidos por TODOS los proyectos** |
| `.env.<p>.local` | ❌ No (gitignored por patrón `.env.*`) | override puntual de UN proyecto (p.ej. rotar Postgres solo en local para l1-copilot); normalmente no hace falta |

**Bootstrap inicial** (una vez, sirve para todos los proyectos):

```bash
cp infra/.env.local.example infra/.env.local
# editar el fichero y poner tu key de https://aistudio.google.com/app/apikey
```

Variables nuevas a tener en cuenta (la plantilla las documenta):

- `AUTOOPS_MCP_TOKEN` — **obligatoria** para desplegar AutoOps (`openssl rand -hex 32`): protege `/mcp` con la cabecera `X-MCP-Token`. El cliente MCP necesita el mismo valor en su variable de entorno `AUTOOPS_MCP_TOKEN` (el `.mcp.json` del repo la lee de ahí; en Windows, variable de entorno de usuario y reiniciar el cliente).
- `AUTOOPS_ADMIN_TOKEN` — obligatoria: protege `/admin/*` (ingesta) con `X-Admin-Token`.
- `COPILOT_AUTH_TOKEN_SECRET` — **opcional** (`openssl rand -base64 32`): firma los tokens de sesión demo del L1 Copilot (Secret `copilot-auth-token`). Vacía, el backend genera uno aleatorio en cada arranque y los tokens no sobreviven a un reinicio.
- `LANGFUSE_*` — las genera `09-setup-langfuse.sh` (proyecto autoops) o se copian a mano (proyecto l1-copilot), ver §8.

### Guarda de variables vacías

`deploy.sh` aborta antes de construir la imagen o tocar el clúster si alguna variable mapeada en `SECRETS_BACKEND`/`SECRETS_FRONTEND` del componente está vacía o ausente en los `.env`; el error lista solo los nombres. Las realmente opcionales se declaran en `OPTIONAL_SECRET_VARS=(...)` de `infra/projects/<p>.env` (hoy `WIKIJS_API_KEY` en autoops y `COPILOT_AUTH_TOKEN_SECRET` en l1-copilot; `AUTOOPS_MCP_TOKEN` es obligatoria a propósito: sin ella `/mcp` quedaría abierto) y solo avisan; `--allow-empty` degrada el error a aviso para un caso puntual. Aunque se permita vacío, una clave vacía nunca pisa un valor no vacío que ya tenga el Secret en el clúster. Pruebas sin clúster: `bash infra/scripts/test/deploy-guards.sh`.

### Flujo Secret → variable de entorno

```
infra/.env.local  (+ .env.<p>.local si hace falta override)   (fuente de verdad)
        │
        ▼  deploy.sh → sync_secrets()
kubectl create secret generic <secret> --dry-run=client -o yaml | kubectl apply
        │
        ▼  helm upgrade --install (chart generic-app)
Deployment.spec.containers[].env[].valueFrom.secretKeyRef
        │
        ▼  pod en running
La env var aparece en el contenedor: $GEMINI_API_KEY, $SPRING_DATASOURCE_PASSWORD, …
```

Mapping configurado en el **descriptor del proyecto** (`infra/projects/<p>.env`):

```bash
# infra/projects/l1-copilot.env
declare -gA SECRETS_BACKEND=(
  [gemini-api-key]="GEMINI_API_KEY"
  [l1-copilot-db]="L1_COPILOT_DB_USER L1_COPILOT_DB_PASSWORD"
  [langfuse-api-keys]="LANGFUSE_L1COPILOT_PUBLIC_KEY LANGFUSE_L1COPILOT_SECRET_KEY"
  [copilot-auth-token]="COPILOT_AUTH_TOKEN_SECRET"          # opcional (OPTIONAL_SECRET_VARS)
)
# infra/projects/autoops.env  (Weaviate sin auth)
declare -gA SECRETS_BACKEND=(
  [autoops-llm-secret]="GEMINI_API_KEY GITHUB_TOKEN"
  [wikijs-ingestion-secret]="WIKIJS_API_KEY"                # opcional (OPTIONAL_SECRET_VARS)
  [autoops-admin-secret]="AUTOOPS_ADMIN_TOKEN"
  [autoops-mcp-token]="AUTOOPS_MCP_TOKEN"
  [langfuse-api-keys]="LANGFUSE_AUTOOPS_PUBLIC_KEY LANGFUSE_AUTOOPS_SECRET_KEY"
)
```

Añadir un Secret nuevo = añadir una entrada al map del descriptor + declarar la clave
correspondiente en `.env.<p>` (placeholder), `.env.local` (si es compartida entre
proyectos) o `.env.<p>.local` (si es específica de uno solo). El chart ya consume el
Secret vía `secretEnv` en el values file correspondiente.

### Backend local (Spring Boot) usando las mismas variables

El perfil `dev` solo necesita `GEMINI_API_KEY` (Postgres queda en H2; `COPILOT_AUTH_TOKEN_SECRET` es opcional). Tres formas de inyectarla en IntelliJ — usa la que prefieras:

1. **Plugin [EnvFile](https://plugins.jetbrains.com/plugin/7861-envfile)** (recomendado): en `.run/l1-copilot - Backend.run.xml` añade `infra/.env.local` y `infra/.env.l1-copilot.local` (en ese orden) como ficheros de entorno. Mismo source de verdad que el deploy.
2. **Variables en la run config**: edita `.run/l1-copilot - Backend.run.xml` y añade `<env name="GEMINI_API_KEY" value="..." />` (queda commiteada — solo si te da igual).
3. **Shell**: exporta antes de arrancar IntelliJ — `source infra/.env.local`.

### Estrategia de Secrets: evolución futura

La función `sync_secrets()` del script aísla todo el manejo de credenciales. Migrar a otra estrategia (SOPS+age, Sealed Secrets, External Secrets + Vault) **solo toca esa función**; el resto del flujo (namespace, chart, values, run configs) no cambia.
