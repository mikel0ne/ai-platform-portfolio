# Sizes the BuildKit cache cap to the images every stack needs at once, parked ones included.
# Called by the start launchers (portfolio and ai-lab): at that point dockerd and the Kubernetes API answer,
# which is not guaranteed while the provisioning scripts run. The value goes to a file on the VM data disk
# that provisioning/docker-builder-gc.start reads at the next Rancher Desktop start, and to daemon.json now.
param(
    [string[]]$AlwaysKeepImages = @('registry:2', 'judge-zeroshot:1.0'),
    [string[]]$SystemImagePatterns = @('^rancher/', '^ghcr\.io/rancher-sandbox/'),
    [double]$Margin = 1.25,
    [int]$MinGB = 10,
    [int]$MaxGB = 50,
    [int]$CacheDays = 7,
    [switch]$Force
)
$ErrorActionPreference = 'Continue'
$rdBin = 'C:\Program Files\Rancher Desktop\resources\resources\win32\bin'
if (-not (Get-Command kubectl -ErrorAction SilentlyContinue) -and (Test-Path $rdBin)) { $env:PATH = "$env:PATH;$rdBin" }
$ValueFile = '/var/lib/docker-builder-keep-storage'
$StateFile = '/var/lib/docker-builder-keep-storage.state'

# An elevated Rancher Desktop only admits administrators on the docker pipe: then docker runs inside the VM.
& docker info *> $null
$nativeDocker = ($LASTEXITCODE -eq 0)
function Invoke-Docker { if ($nativeDocker) { & docker @args 2>$null } else { & rdctl shell -- docker @args 2>$null } }

function ConvertFrom-DockerSize([string]$s) {
    if ($s -notmatch '^([\d.]+)\s*([kMGT]?)B$') { return 0 }
    return [double]$Matches[1] * @{ '' = 1; 'k' = 1e3; 'M' = 1e6; 'G' = 1e9; 'T' = 1e12 }[$Matches[2]]
}

function ConvertTo-LocalRef([string]$ref) {
    $r = $ref -replace '^docker\.io/', '' -replace '^library/', ''
    if ($r -notmatch '@' -and $r -notmatch ':[^/]+$') { $r += ':latest' }
    return $r
}

$raw = & kubectl get pods,deployments,statefulsets,daemonsets,cronjobs,jobs -A -o json 2>$null
if ($LASTEXITCODE -ne 0) { Write-Host '    [!]  builder cache: kubectl did not answer, limit left as is'; exit 0 }
$refs = foreach ($o in (($raw -join "`n") | ConvertFrom-Json -Depth 100).items) {
    $spec = switch ($o.kind) { 'Pod' { $o.spec } 'CronJob' { $o.spec.jobTemplate.spec.template.spec } default { $o.spec.template.spec } }
    foreach ($c in @($spec.initContainers) + @($spec.containers) | Where-Object { $_ }) { $c.image }
}

# One `docker images` call resolves most refs; only the ones it cannot map go through a batched inspect.
$local = @{}
foreach ($line in Invoke-Docker images --no-trunc --format '{{.Repository}}:{{.Tag}} {{.ID}}') {
    $name, $id = "$line".Split(' ')
    if ($id) { $local[$name] = $id }
}
$needed = @{}
$unresolved = foreach ($ref in @($refs) + $AlwaysKeepImages | Sort-Object -Unique) {
    $id = $local[(ConvertTo-LocalRef $ref)]
    if ($id) { $needed[$id] = $true } else { $ref }
}
if ($unresolved) { foreach ($id in Invoke-Docker image inspect --format '{{.Id}}' @unresolved) { if ($id) { $needed["$id".Trim()] = $true } } }

# The limit only depends on the needed image set: reuse it while that set is unchanged and the result is recent.
$key = [BitConverter]::ToString([Security.Cryptography.SHA256]::HashData(
        [Text.Encoding]::UTF8.GetBytes((($needed.Keys | Sort-Object) -join "`n")))).Replace('-', '').ToLower()
$now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$state = "$(& rdctl shell -- sh -c "cat $StateFile 2>/dev/null; echo; cat $ValueFile 2>/dev/null" 2>$null)".Split(' ', [StringSplitOptions]::RemoveEmptyEntries)
if (-not $Force -and $state.Count -ge 4 -and $state[0] -eq $key -and ($now - [long]$state[1]) -lt $CacheDays * 86400 -and $state[3] -match '^\d+GB$') {
    $age = [Math]::Round(($now - [long]$state[1]) / 86400, 1)
    Write-Host ("    builder cache: image set unchanged, limit {0} kept (images needed {1} GB, computed {2} days ago)" -f $state[3], $state[2], $age)
    exit 0
}

$df = @(Invoke-Docker system df -v --format '{{json .Images}}' | ConvertFrom-Json)
$all = ConvertFrom-DockerSize ((Invoke-Docker system df --format '{{json .}}' | ConvertFrom-Json | Where-Object Type -eq 'Images').Size)
if (-not $df -or -not $all) { Write-Host '    [!]  builder cache: docker system df did not answer, limit left as is'; exit 0 }
# Total minus what only the other images hold: shared layers count once.
$removable = 0
foreach ($i in $df) {
    $ref = "$($i.Repository):$($i.Tag)"
    if ($needed[$i.ID] -or ($SystemImagePatterns | Where-Object { $ref -match $_ })) { continue }
    $removable += ConvertFrom-DockerSize $i.UniqueSize
}
$neededGB = ($all - $removable) / 1e9
$limitGB = [Math]::Min($MaxGB, [Math]::Max($MinGB, [Math]::Ceiling($neededGB * $Margin / 5) * 5))
$limit = "${limitGB}GB"
$neededText = $neededGB.ToString('0.0', [Globalization.CultureInfo]::InvariantCulture)

$sh = "echo $limit > $ValueFile; echo '$key $now $neededText' > $StateFile; f=/etc/docker/daemon.json; [ -f `$f ] && grep -q defaultKeepStorage `$f && sed -i 's/`"defaultKeepStorage`": *`"[^`"]*`"/`"defaultKeepStorage`": `"$limit`"/' `$f; grep -o 'defaultKeepStorage[^,}]*' `$f"
$applied = & rdctl shell -- sudo sh -c $sh 2>$null
Write-Host ("    builder cache: images needed by all stacks {0} GB -> limit {1} (daemon.json: {2}; takes effect at the next Rancher Desktop start)" -f $neededText, $limit, "$applied".Trim())
exit 0
