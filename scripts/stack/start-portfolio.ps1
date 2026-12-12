param()
. "$PSScriptRoot\common.ps1"

function Invoke-StartPortfolio {
    if (-not (Confirm-Rancher)) { return 1 }
    if (-not (Start-Registry)) { return 1 }
    $ws = @(Get-Workloads)
    if ($ws.Count -eq 0) { Write-Warn 'No portfolio workloads found'; return 0 }

    $failed = $false
    $pending = @()
    foreach ($stage in (Get-StageList $ws)) {
        $items = @($stage.Group)
        if (-not (Test-ApiUp)) { Write-Fail 'The Kubernetes API stopped answering (was Rancher Desktop shut down?)'; return 1 }
        Write-Step "Starting $($items[0].Group)"
        foreach ($w in $items) { Start-Workload $w }
        $toWait = @($pending) + @($items | Where-Object { $_.Kind -eq 'daemonset' -or $_.Desired -gt 0 -or (Test-Parked $_) })
        if ($items[0].DeferWait) {
            $pending = $toWait
            Write-Host '    Readiness checked with the next group (it depends on its operator)'
            continue
        }
        $pending = @()
        if ($toWait.Count -eq 0) { continue }
        $label = (@($toWait | Select-Object -ExpandProperty Group -Unique) -join ' + ')
        Write-Host '    Waiting for readiness' -NoNewline
        $ok = Wait-Until { @($toWait | Where-Object { -not (Test-WorkloadReady $_) }).Count -eq 0 } $items[0].Timeout "$label to be Ready"
        if ($ok) { Write-Host ''; Write-Ok "$label Ready" } else {
            $failed = $true
            $toWait | Where-Object { -not (Test-WorkloadReady $_) } | ForEach-Object { Write-Fail "not Ready: $($_.Namespace)/$($_.Kind)/$($_.Name)" }
        }
    }

    Write-Step 'Resuming CronJobs parked by stop-portfolio'
    Set-CronJobsSuspended (Get-PortfolioNamespaces) $false

    Write-Step 'Docker build cache limit'
    & (Get-Process -Id $PID).Path -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot '..\..\infra\rancher\set-builder-cache-limit.ps1')

    Write-Step 'Portfolio state'
    Show-GroupTable
    Write-Step 'URLs'
    Show-Urls
    if ($failed) { return 1 }
    Write-Ok 'Portfolio running'
    return 0
}

exit (Invoke-StartPortfolio)
