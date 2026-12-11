param([switch]$Force)
. "$PSScriptRoot\common.ps1"

if (-not (Confirm-Rancher)) { exit 1 }
$running = @(Get-RunningPortfolioPods)
if ($running.Count -gt 0 -and -not $Force) {
    Write-Warn "$($running.Count) portfolio pods are running and pull their images from the registry."
    Write-Warn 'Run stop-portfolio first, or stop-registry.bat -Force to stop it anyway.'
    exit 1
}
Stop-Registry
exit 0
