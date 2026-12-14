param()
. "$PSScriptRoot\common.ps1"

Write-Host ''
Write-Host 'stop-all parks the portfolio, then shuts Rancher Desktop down (rdctl shutdown).' -ForegroundColor Yellow
Write-Host 'That frees all the memory of the Rancher VM, and it also stops the ollama container' -ForegroundColor Yellow
Write-Host 'and every other Docker container running in Rancher Desktop, and the pods of the' -ForegroundColor Yellow
Write-Host "other stacks ($($OtherStackNamespaces -join ', ')), which are not parked." -ForegroundColor Yellow
Write-Host 'Data is kept (PVCs and Docker volumes). The portfolio stays parked when Rancher Desktop' -ForegroundColor Yellow
Write-Host 'starts again, until start-portfolio; the registry is never parked and comes back with it.' -ForegroundColor Yellow
$answer = Read-Host 'Stop everything? (y/N)'
if ($answer -notmatch '^(y|yes|s|si)$') { Write-Host 'Cancelled.'; exit 0 }

if ((Get-RancherVmState) -eq 'STARTED') {
    & "$PSScriptRoot\stop-portfolio.ps1"
    if ($LASTEXITCODE -ne 0) { Write-Warn 'stop-portfolio reported problems; shutting down anyway.' }
} else {
    Write-Ok 'Rancher Desktop is already stopped'
    exit 0
}

Write-Step 'Shutting Rancher Desktop down'
& rdctl shutdown
if ($LASTEXITCODE -ne 0) { Write-Fail 'rdctl shutdown failed'; exit 1 }
Write-Ok 'Rancher Desktop stopped: memory freed'
exit 0
