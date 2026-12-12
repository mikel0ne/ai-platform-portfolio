# Rancher Desktop provisioning scripts

Rancher Desktop runs every `*.start` file in `%LOCALAPPDATA%\rancher-desktop\provisioning\`
inside the `rancher-desktop` WSL distro at each start, in lexical order, before its services.
This folder is the versioned copy; Rancher Desktop does not read it from here.

| File | What it does |
|---|---|
| `docker-builder-gc.start` | Reads the limit from `/var/lib/docker-builder-keep-storage` (written by `../set-builder-cache-limit.ps1`, which the start launchers run: the images all stacks need x1.25, 10-50 GB; 35 GB if the file is missing) and sets `defaultKeepStorage` in `/etc/docker/daemon.json`, inserting the `builder` key if absent. Caps the BuildKit build cache only; images and containers are not affected (see `INFRA.md`) |
| `registry-hosts.start` | If the VM's `/etc/hosts` has no `registry.local`, appends `127.0.0.1 registry.local` (used by dockerd to push and by kubelet, through dockerd, to pull) |

Why `registry-hosts.start` is needed: `/etc/wsl.conf` sets `generateHosts = false`, and at each start
Rancher Desktop rewrites the VM's `/etc/hosts` from the `rancher-desktop-data` distro's `/etc/hosts`
(empty by default) plus its own `host.rancher-desktop.internal` block. That runs before the provisioning
scripts, so any line added by hand is lost and the script puts it back.

Only `registry.local` is needed inside the VM. The other `*.local` names (`autoops`, `l1-copilot`,
`grafana`, `wiki`, `postgres`, `langfuse`) are used from Windows only and go in the Windows hosts file
(`infra/scripts/add-host.ps1`); pods reach services by their `*.svc.cluster.local` names.

## Install

`../install-provisioning.ps1` is the only installer: it copies each `*.start` that is missing or different
(with LF line endings) and reports the rest as up to date, so it can run any number of times. `-Check` only
reports and exits 1 if a copy is missing or different. The files are static, so this is a one-time manual step:
run it again only after reinstalling Rancher Desktop, moving to another PC or changing a `*.start` here. Nothing
checks it on every run. Changes apply at the next Rancher Desktop start.

```powershell
pwsh infra\rancher\install-provisioning.ps1          # install what differs
pwsh infra\rancher\install-provisioning.ps1 -Check   # report only
```

Status: verified on cold starts (`rdctl shutdown`, then Rancher Desktop opened normally, not elevated) on 2026-12-11 and 2026-12-12. On 2026-12-12 a limit of `40GB` written on purpose to `/var/lib/docker-builder-keep-storage` showed up in the regenerated `daemon.json` (then set back to 35 GB), and the rewritten `/etc/hosts` had `registry.local` again. Not verified after a Factory Reset.
