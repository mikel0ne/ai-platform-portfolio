$ErrorActionPreference = 'Continue'
Set-StrictMode -Version 2

$RancherBin = 'C:\Program Files\Rancher Desktop\resources\resources\win32\bin'
if (-not (Get-Command kubectl -ErrorAction SilentlyContinue) -and (Test-Path $RancherBin)) {
    $env:PATH = "$env:PATH;$RancherBin"
}

$ReplicasAnnotation = 'parking/replicas'
$DaemonSetAnnotation = 'parking/daemonset'
$CronJobAnnotation = 'parking/cronjob'
$ParkNodeLabel = 'parking/parked'
$RegistryNamespace = 'registry'
$RegistryCatalogUrl = 'https://registry.local/v2/_catalog'
$OtherStackNamespaces = @('ai-lab')
$ExcludedNamespaces = @('kube-system', 'kube-public', 'kube-node-lease', $RegistryNamespace) + $OtherStackNamespaces

# Start order is ascending Stage, stop order descending. The ClickHouse operator sits after
# its StatefulSets so it is stopped first (it would scale them back) and started last; their
# pods only turn Ready once the operator sets its readiness gate, hence DeferWait.
$Groups = @(
    @{ Name = 'cert-manager';        Stage = 10; Timeout = 300; Match = { param($w) $w.Namespace -eq 'cert-manager' } }
    @{ Name = 'databases';           Stage = 20; Timeout = 300; Match = { param($w) ($w.Namespace -eq 'infra' -and $w.Name -match 'postgres') -or ($w.Namespace -eq 'langfuse' -and $w.Name -match 'postgresql|redis|s3') } }
    @{ Name = 'weaviate+reranker';   Stage = 30; Timeout = 600; Match = { param($w) $w.Namespace -eq 'infra' } }
    @{ Name = 'clickhouse+keeper';   Stage = 40; Timeout = 600; DeferWait = $true; Match = { param($w) $w.Owner -in @('ClickHouseCluster', 'KeeperCluster') } }
    @{ Name = 'clickhouse-operator'; Stage = 45; Timeout = 300; Match = { param($w) $w.Namespace -eq 'clickhouse-operator' } }
    @{ Name = 'langfuse';            Stage = 50; Timeout = 600; Match = { param($w) $w.Namespace -eq 'langfuse' } }
    @{ Name = 'observability';       Stage = 60; Timeout = 300; Match = { param($w) $w.Namespace -eq 'observability' } }
    @{ Name = 'wiki';                Stage = 70; Timeout = 300; Match = { param($w) $w.Namespace -eq 'wiki' } }
    @{ Name = 'other';               Stage = 80; Timeout = 300; Match = { param($w) $w.Namespace -notin @('autoops', 'l1-copilot') } }
    @{ Name = 'apps';                Stage = 90; Timeout = 600; Match = { param($w) $true } }
)

$HealthPaths = @{
    'l1-copilot.local' = '/api/actuator/health'
    'autoops.local'    = '/actuator/health'
    'grafana.local'    = '/api/health'
    'langfuse.local'   = '/api/public/health'
    'wiki.local'       = '/healthz'
}

function Write-Step([string]$Text) { Write-Host ""; Write-Host "==> $Text" -ForegroundColor Cyan }
function Write-Ok([string]$Text) { Write-Host "    [ok] $Text" -ForegroundColor Green }
function Write-Warn([string]$Text) { Write-Host "    [!]  $Text" -ForegroundColor Yellow }
function Write-Fail([string]$Text) { Write-Host "    [x]  $Text" -ForegroundColor Red }

function Invoke-Kube {
    $out = & kubectl @args 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return ($out -join "`n")
}

# Windows PowerShell 5.1 strips the double quotes of native arguments, so patches travel in a file.
function Invoke-KubePatch([string]$Ref, [string]$Namespace, [string]$Type, [string]$Json) {
    $file = [System.IO.Path]::GetTempFileName()
    try {
        [System.IO.File]::WriteAllText($file, $Json)
        $out = Invoke-Kube patch $Ref -n $Namespace --type $Type --patch-file $file
        if ($null -eq $out) { Write-Warn "patch failed: $Namespace/$Ref" }
    } finally { Remove-Item $file -ErrorAction SilentlyContinue }
}

function Invoke-KubeChecked {
    $out = Invoke-Kube @args
    if ($null -eq $out) { Write-Fail "kubectl $($args -join ' ') failed"; return $false }
    return $true
}

function Get-KubeJson {
    $raw = Invoke-Kube @args
    if (-not $raw) { return $null }
    return $raw | ConvertFrom-Json
}

function Test-DockerUp {
    & docker info *> $null
    return ($LASTEXITCODE -eq 0)
}

function Get-RancherVmState {
    $raw = & rdctl api /v1/backend_state 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $raw) { return 'STOPPED' }
    try { return (($raw -join '') | ConvertFrom-Json).vmState } catch { return 'UNKNOWN' }
}

function Test-ApiUp {
    & kubectl get --raw /readyz --request-timeout=5s *> $null
    return ($LASTEXITCODE -eq 0)
}

function Test-NodeReady {
    $nodes = Get-KubeJson get nodes -o json --request-timeout=5s
    if (-not $nodes -or $nodes.items.Count -eq 0) { return $false }
    foreach ($n in $nodes.items) {
        $ready = $n.status.conditions | Where-Object { $_.type -eq 'Ready' }
        if (-not $ready -or $ready.status -ne 'True') { return $false }
    }
    return $true
}

function Wait-Until([scriptblock]$Condition, [int]$TimeoutSec, [string]$What) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (& $Condition) { return $true }
        Write-Host '.' -NoNewline
        Start-Sleep -Seconds 5
    }
    Write-Host ''
    Write-Fail "Timed out after $TimeoutSec s waiting for $What"
    return $false
}

function Confirm-Rancher {
    Write-Step 'Rancher Desktop'
    $up = (Test-DockerUp) -or ((Get-RancherVmState) -eq 'STARTED')
    if (-not $up) {
        Write-Warn 'Rancher Desktop is not running: starting it with its saved settings (rdctl start)...'
        # No setting flags on purpose: rdctl start --<setting> rewrites the saved configuration.
        # Start-Process because the app inherits rdctl's stdout and a captured call would never return.
        Start-Process -FilePath (Get-Command rdctl).Source -ArgumentList 'start' -WindowStyle Hidden
        if (-not (Wait-Until { (Get-RancherVmState) -eq 'STARTED' } 600 'the Rancher Desktop VM')) { return $false }
    }
    Write-Ok 'Rancher Desktop VM running'
    if (-not (Test-NodeReady)) {
        Write-Host '    Waiting for the Kubernetes node to be Ready' -NoNewline
        if (-not (Wait-Until { Test-NodeReady } 600 'kubectl get nodes = Ready (is Kubernetes enabled in Rancher Desktop?)')) { return $false }
        Write-Host ''
    }
    Write-Ok 'Kubernetes node Ready'
    return $true
}

function Get-Workloads([string[]]$Namespaces) {
    $result = @()
    $data = Get-KubeJson get 'deployments,statefulsets,daemonsets' -A -o json
    if (-not $data) { return $result }
    foreach ($i in $data.items) {
        $ns = $i.metadata.namespace
        if ($Namespaces) { if ($ns -notin $Namespaces) { continue } }
        elseif ($ns -in $ExcludedNamespaces) { continue }
        $ann = @{}
        if ($i.metadata.PSObject.Properties['annotations'] -and $i.metadata.annotations) {
            foreach ($p in $i.metadata.annotations.PSObject.Properties) { $ann[$p.Name] = $p.Value }
        }
        $owner = ''
        if ($i.metadata.PSObject.Properties['ownerReferences'] -and $i.metadata.ownerReferences) { $owner = $i.metadata.ownerReferences[0].kind }
        $st = $i.status
        if ($i.kind -eq 'DaemonSet') {
            $desired = [int]$st.desiredNumberScheduled
            $ready = [int]$st.numberReady
            $current = [int]$st.currentNumberScheduled
        } else {
            $desired = [int]$i.spec.replicas
            $ready = 0; if ($st.PSObject.Properties['readyReplicas']) { $ready = [int]$st.readyReplicas }
            $current = 0; if ($st.PSObject.Properties['replicas']) { $current = [int]$st.replicas }
        }
        $w = [pscustomobject]@{
            Kind = $i.kind.ToLower(); Namespace = $ns; Name = $i.metadata.name; Owner = $owner
            Desired = $desired; Ready = $ready; Current = $current; Annotations = $ann; Group = $null; Stage = 0; Timeout = 300; DeferWait = $false
        }
        foreach ($g in $Groups) {
            if (& $g.Match $w) { $w.Group = $g.Name; $w.Stage = $g.Stage; $w.Timeout = $g.Timeout; $w.DeferWait = $g.ContainsKey('DeferWait'); break }
        }
        $result += $w
    }
    return $result
}

function Get-CronJobs([string[]]$Namespaces) {
    $data = Get-KubeJson get cronjobs -A -o json
    if (-not $data) { return @() }
    return @($data.items | Where-Object {
        if ($Namespaces) { $_.metadata.namespace -in $Namespaces } else { $_.metadata.namespace -notin $ExcludedNamespaces }
    })
}

function Test-Parked($w) {
    if ($w.Kind -eq 'daemonset') { return $w.Annotations.ContainsKey($DaemonSetAnnotation) }
    return $w.Annotations.ContainsKey($ReplicasAnnotation)
}

function Stop-Workload($w) {
    $ref = "$($w.Kind)/$($w.Name)"
    if ($w.Kind -eq 'daemonset') {
        if (-not (Test-Parked $w)) {
            Invoke-KubeChecked annotate $ref -n $w.Namespace "$DaemonSetAnnotation=node-selector" --overwrite | Out-Null
        }
        $patch = '{"spec":{"template":{"spec":{"nodeSelector":{"' + $ParkNodeLabel + '":"true"}}}}}'
        Invoke-KubePatch $ref $w.Namespace 'merge' $patch
        Write-Host "    parked   $($w.Namespace)/$ref (unschedulable nodeSelector)"
        return
    }
    if ($w.Desired -eq 0) {
        if (Test-Parked $w) { Write-Host "    already  $($w.Namespace)/$ref" } else { Write-Warn "$($w.Namespace)/$ref is at 0 replicas and was not parked by this script: left alone" }
        return
    }
    if (-not (Invoke-KubeChecked annotate $ref -n $w.Namespace "$ReplicasAnnotation=$($w.Desired)" --overwrite)) { return }
    if (-not (Invoke-KubeChecked scale $ref -n $w.Namespace --replicas=0)) { return }
    Write-Host "    scaled   $($w.Namespace)/$ref $($w.Desired) -> 0"
}

function Start-Workload($w) {
    $ref = "$($w.Kind)/$($w.Name)"
    if ($w.Kind -eq 'daemonset') {
        if (Test-Parked $w) {
            $escaped = $ParkNodeLabel -replace '/', '~1'
            Invoke-KubePatch $ref $w.Namespace 'json' ('[{"op":"remove","path":"/spec/template/spec/nodeSelector/' + $escaped + '"}]')
            Invoke-KubeChecked annotate $ref -n $w.Namespace "$DaemonSetAnnotation-" | Out-Null
            Write-Host "    unparked $($w.Namespace)/$ref"
        } else { Write-Host "    running  $($w.Namespace)/$ref" }
        return
    }
    if (Test-Parked $w) {
        $n = [int]$w.Annotations[$ReplicasAnnotation]
        if (-not (Invoke-KubeChecked scale $ref -n $w.Namespace --replicas=$n)) { return }
        Invoke-KubeChecked annotate $ref -n $w.Namespace "$ReplicasAnnotation-" | Out-Null
        Write-Host "    scaled   $($w.Namespace)/$ref 0 -> $n"
    } elseif ($w.Desired -eq 0) {
        Write-Warn "$($w.Namespace)/$ref is at 0 replicas without a parking record: left at 0"
    } else {
        Write-Host "    running  $($w.Namespace)/$ref ($($w.Desired) replicas)"
    }
}

function Test-WorkloadReady($w) {
    $ref = "$($w.Kind)/$($w.Name)"
    $o = Get-KubeJson get $ref -n $w.Namespace -o json
    if (-not $o) { return $false }
    if ($w.Kind -eq 'daemonset') {
        return ([int]$o.status.desiredNumberScheduled -gt 0 -and [int]$o.status.numberReady -eq [int]$o.status.desiredNumberScheduled)
    }
    $ready = 0; if ($o.status.PSObject.Properties['readyReplicas']) { $ready = [int]$o.status.readyReplicas }
    $updated = $ready
    if ($o.status.PSObject.Properties['updatedReplicas']) { $updated = [int]$o.status.updatedReplicas }
    return ($ready -ge [int]$o.spec.replicas -and $updated -ge [int]$o.spec.replicas)
}

function Get-PodPattern($w) {
    $suffix = switch ($w.Kind) { 'deployment' { '-[a-z0-9]+-[a-z0-9]{5}' } 'statefulset' { '-\d+' } default { '-[a-z0-9]{5}' } }
    return '^' + [regex]::Escape($w.Name) + $suffix + '$'
}

function Test-WorkloadGone($w) {
    $ref = "$($w.Kind)/$($w.Name)"
    $o = Get-KubeJson get $ref -n $w.Namespace -o json
    if (-not $o) { return (Test-ApiUp) }
    if ($w.Kind -eq 'daemonset') { return ([int]$o.status.currentNumberScheduled -eq 0 -and [int]$o.status.numberReady -eq 0) }
    $cur = 0; if ($o.status.PSObject.Properties['replicas']) { $cur = [int]$o.status.replicas }
    if ($cur -ne 0) { return $false }
    # status.replicas of a Deployment already excludes Terminating pods: wait for them too.
    $pods = Invoke-Kube get pods -n $w.Namespace -o 'custom-columns=N:.metadata.name' --no-headers
    if ($null -eq $pods) { return $false }
    $pattern = Get-PodPattern $w
    return (@($pods -split "`n" | Where-Object { $_.Trim() -match $pattern }).Count -eq 0)
}

function Set-CronJobsSuspended([string[]]$Namespaces, [bool]$Suspend) {
    foreach ($c in (Get-CronJobs $Namespaces)) {
        $ns = $c.metadata.namespace; $name = $c.metadata.name
        $marked = $c.metadata.PSObject.Properties['annotations'] -and $c.metadata.annotations -and $c.metadata.annotations.PSObject.Properties[$CronJobAnnotation]
        if ($Suspend -and -not $c.spec.suspend) {
            Invoke-KubeChecked annotate cronjob/$name -n $ns "$CronJobAnnotation=suspended" --overwrite | Out-Null
            Invoke-KubePatch cronjob/$name $ns 'merge' '{"spec":{"suspend":true}}'
            Write-Host "    suspended cronjob $ns/$name"
        } elseif (-not $Suspend -and $marked) {
            Invoke-KubePatch cronjob/$name $ns 'merge' '{"spec":{"suspend":false}}'
            Invoke-KubeChecked annotate cronjob/$name -n $ns "$CronJobAnnotation-" | Out-Null
            Write-Host "    resumed  cronjob $ns/$name"
        }
    }
}

function Get-StageList($workloads, [switch]$Descending) {
    $stages = $workloads | Group-Object Stage | Sort-Object { [int]$_.Name } -Descending:$Descending
    return $stages
}

function Get-PortfolioNamespaces {
    return @(Get-Workloads | Select-Object -ExpandProperty Namespace -Unique)
}

function Get-RunningPortfolioPods {
    $data = Get-KubeJson get pods -A -o json --field-selector=status.phase=Running
    if (-not $data) { return @() }
    return @($data.items | Where-Object { $_.metadata.namespace -notin $ExcludedNamespaces })
}

# ai-lab also pulls its judge image from the registry; only the manual stop-registry.ps1 checks it.
function Get-RunningOtherStackPods {
    $data = Get-KubeJson get pods -A -o json --field-selector=status.phase=Running
    if (-not $data) { return @() }
    return @($data.items | Where-Object { $_.metadata.namespace -in $OtherStackNamespaces })
}

function Test-RegistryCatalog {
    $code = & curl.exe -k -s -o NUL -m 5 -w '%{http_code}' $RegistryCatalogUrl 2>$null
    return ($code -eq '200')
}

function Start-Registry {
    Write-Step 'Registry'
    $ws = @(Get-Workloads @($RegistryNamespace))
    if ($ws.Count -eq 0) { Write-Fail "No workload found in namespace '$RegistryNamespace' (run infra/scripts/02-setup-registry.sh)"; return $false }
    foreach ($w in $ws) {
        if (-not (Test-Parked $w) -and $w.Desired -eq 0 -and $w.Kind -ne 'daemonset') {
            Invoke-KubeChecked scale "$($w.Kind)/$($w.Name)" -n $w.Namespace --replicas=1 | Out-Null
            Write-Host "    scaled   $($w.Namespace)/$($w.Kind)/$($w.Name) 0 -> 1"
        } else { Start-Workload $w }
    }
    Write-Host "    Waiting for $RegistryCatalogUrl" -NoNewline
    if (-not (Wait-Until { Test-RegistryCatalog } 300 $RegistryCatalogUrl)) { return $false }
    Write-Host ''
    Write-Ok "Registry answers at $RegistryCatalogUrl"
    return $true
}

function Stop-Registry {
    Write-Step 'Stopping the registry'
    foreach ($w in (Get-Workloads @($RegistryNamespace))) { Stop-Workload $w }
    Write-Ok 'Registry parked (PVC registry-data kept)'
}

function Get-GroupState($ws) {
    $total = @($ws).Count
    $parked = @($ws | Where-Object { Test-Parked $_ }).Count
    $readyCount = @($ws | Where-Object { -not (Test-Parked $_) -and $_.Desired -gt 0 -and $_.Ready -ge $_.Desired }).Count
    if ($parked -eq $total) {
        $live = @($ws | Where-Object { $_.Current -gt 0 }).Count
        if ($live -gt 0) { return 'Stopping' }
        return 'Parked'
    }
    if ($readyCount -eq $total) { return 'Running' }
    if ($parked -gt 0) { return 'Partial' }
    return 'Starting'
}

function Get-PodMemoryByNamespace {
    $mem = @{}
    $lines = & kubectl top pods -A --no-headers 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    foreach ($l in $lines) {
        $f = $l -split '\s+'
        if ($f.Count -lt 4) { continue }
        $mi = 0
        if ($f[3] -match '^(\d+)Mi$') { $mi = [int]$Matches[1] } elseif ($f[3] -match '^(\d+)Gi$') { $mi = [int]$Matches[1] * 1024 } elseif ($f[3] -match '^(\d+)Ki$') { $mi = [int]([int]$Matches[1] / 1024) }
        $key = "$($f[0])/$($f[1])"
        $mem[$key] = $mi
    }
    return $mem
}

function Show-GroupTable([switch]$WithMemory) {
    $ws = @(Get-Workloads)
    $mem = $null
    if ($WithMemory) { $mem = Get-PodMemoryByNamespace }
    $rows = foreach ($g in ($ws | Group-Object Group | Sort-Object { ($_.Group | Select-Object -First 1).Stage })) {
        $items = @($g.Group)
        $ready = @($items | Where-Object { $_.Desired -gt 0 -and $_.Ready -ge $_.Desired }).Count
        $row = [ordered]@{ Group = $g.Name; State = Get-GroupState $items; Ready = "$ready/$($items.Count)" }
        if ($mem) {
            $sum = 0
            foreach ($w in $items) {
                $podPattern = Get-PodPattern $w
                foreach ($k in $mem.Keys) {
                    $parts = $k -split '/', 2
                    if ($parts[0] -eq $w.Namespace -and $parts[1] -match $podPattern) { $sum += $mem[$k] }
                }
            }
            $row['MemMi'] = $sum
        }
        $row['Workloads'] = (($items | ForEach-Object { "$($_.Namespace)/$($_.Name)" }) -join ', ')
        [pscustomobject]$row
    }
    $rows | Format-Table -AutoSize -Wrap | Out-String -Width 200 | Write-Host
}

function Show-Urls {
    $ing = Get-KubeJson get ingress -A -o json
    $rows = @()
    $rows += [pscustomobject]@{ Url = $RegistryCatalogUrl; Status = $(if (Test-RegistryCatalog) { 'UP' } else { 'DOWN' }) }
    if ($ing) {
        foreach ($i in $ing.items) {
            foreach ($r in $i.spec.rules) {
                $h = $r.host
                $path = '/'
                if ($HealthPaths.ContainsKey($h)) { $path = $HealthPaths[$h] }
                $code = & curl.exe -k -s -o NUL -m 10 -w '%{http_code}' "http://$h$path" 2>$null
                $rows += [pscustomobject]@{ Url = "http://$h$path"; Status = $(if ($code -eq '200') { 'UP' } else { "HTTP $code" }) }
            }
        }
    }
    $rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
}
