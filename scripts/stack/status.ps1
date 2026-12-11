param()
. "$PSScriptRoot\common.ps1"

Write-Step 'Rancher Desktop'
$vm = Get-RancherVmState
Write-Host "    VM state : $vm"
if ($vm -ne 'STARTED') { Write-Warn 'Rancher Desktop is stopped: everything is off.'; exit 0 }
Write-Host "    Docker   : $(if (Test-DockerUp) { 'reachable' } else { 'not reachable from this user (docker info failed)' })"
Write-Host "    Node     : $(if (Test-NodeReady) { 'Ready' } else { 'not Ready' })"

Write-Step 'Registry'
$reg = @(Get-Workloads @($RegistryNamespace))
if ($reg.Count -eq 0) { Write-Warn 'not installed' } else {
    Write-Host "    State    : $(Get-GroupState $reg)"
    Write-Host "    Catalog  : $(if (Test-RegistryCatalog) { "UP ($RegistryCatalogUrl)" } else { 'DOWN' })"
}

Write-Step 'Portfolio groups (MemMi = memory used by their pods)'
Show-GroupTable -WithMemory

Write-Step 'Memory'
$top = & kubectl top node --no-headers 2>$null
if ($LASTEXITCODE -eq 0) { Write-Host "    Kubernetes node : $(($top -split '\s+')[3]) used ($(($top -split '\s+')[4]))" }
$free = & rdctl shell free -m 2>$null
if ($LASTEXITCODE -eq 0) {
    $m = ($free | Where-Object { $_ -match '^Mem:' }) -split '\s+'
    Write-Host "    Rancher VM      : $($m[2]) MiB used of $($m[1]) MiB (page cache $($m[5]) MiB, available $($m[6]) MiB)"
}
exit 0
