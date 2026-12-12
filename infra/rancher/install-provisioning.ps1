# Installs provisioning/*.start into Rancher Desktop's provisioning folder, only the ones that differ.
# Idempotent; -Check only reports and exits 1 if any installed copy is missing or different.
# Rancher Desktop runs them inside the VM at its next start, so they must keep LF line endings.
param([switch]$Check)
$source = Join-Path $PSScriptRoot 'provisioning'
$target = Join-Path $env:LOCALAPPDATA 'rancher-desktop\provisioning'
$stale = 0
foreach ($f in Get-ChildItem $source -Filter '*.start') {
    $want = [IO.File]::ReadAllText($f.FullName).Replace("`r`n", "`n")
    $dest = Join-Path $target $f.Name
    $have = if (Test-Path $dest) { [IO.File]::ReadAllText($dest) } else { $null }
    if ($have -ceq $want) { Write-Host "    provisioning: $($f.Name) up to date"; continue }
    $stale++
    $what = if ($null -eq $have) { 'missing' } else { 'different' }
    if ($Check) { Write-Host "    provisioning: $($f.Name) $what"; continue }
    New-Item -ItemType Directory -Force $target | Out-Null
    [IO.File]::WriteAllText($dest, $want, [Text.UTF8Encoding]::new($false))
    Write-Host "    provisioning: $($f.Name) $what -> installed (applies at the next Rancher Desktop start)"
}
if ($Check -and $stale) { exit 1 }
exit 0
