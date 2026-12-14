param([switch]$Force)
. "$PSScriptRoot\common.ps1"

if (-not (Confirm-Rancher)) { exit 1 }
$running = @(Get-RunningPortfolioPods) + @(Get-RunningOtherStackPods)
if ($running.Count -gt 0 -and -not $Force) {
    Write-Warn "$($running.Count) pods of the portfolio or ai-lab are running and pull their images from the registry."
    Write-Warn 'Park them first (stop-portfolio, stop-ai-lab), or stop-registry.bat -Force to stop it anyway.'
    exit 1
}
Stop-Registry
exit 0
