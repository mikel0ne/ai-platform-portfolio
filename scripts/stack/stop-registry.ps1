param([switch]$Force)
. "$PSScriptRoot\common.ps1"

# Manual maintenance only: the registry is meant to be always on, and no launcher calls this script.
Write-Warn 'MANUAL ONLY: the registry is always on and both stacks (portfolio, ai-lab) pull from it.'
Write-Warn 'No stop script parks it; start-portfolio, start-ai-lab or start-registry bring it back.'
if (-not (Confirm-Rancher)) { exit 1 }
$running = @(Get-RunningPortfolioPods) + @(Get-RunningOtherStackPods)
if ($running.Count -gt 0 -and -not $Force) {
    Write-Warn "$($running.Count) pods of the portfolio or ai-lab are running and pull their images from the registry."
    Write-Warn 'Park them first (stop-portfolio, stop-ai-lab), or run this script with -Force to stop it anyway.'
    exit 1
}
Stop-Registry
exit 0
