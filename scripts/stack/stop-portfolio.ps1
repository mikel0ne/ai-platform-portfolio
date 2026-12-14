param()
. "$PSScriptRoot\common.ps1"

function Invoke-StopPortfolio {
    if (-not (Confirm-Rancher)) { return 1 }
    $ws = @(Get-Workloads)
    if ($ws.Count -eq 0) { Write-Warn 'No portfolio workloads found'; return 0 }

    Write-Step 'Suspending CronJobs of the portfolio'
    Set-CronJobsSuspended (Get-PortfolioNamespaces) $true

    $failed = $false
    foreach ($stage in (Get-StageList $ws -Descending)) {
        $items = @($stage.Group)
        if (-not (Test-ApiUp)) { Write-Fail 'The Kubernetes API stopped answering (was Rancher Desktop shut down?)'; return 1 }
        Write-Step "Stopping $($items[0].Group)"
        foreach ($w in $items) { Stop-Workload $w }
        Write-Host '    Waiting for the pods to terminate' -NoNewline
        $timeout = $items[0].Timeout
        $ok = Wait-Until { @($items | Where-Object { -not (Test-WorkloadGone $_) }).Count -eq 0 } $timeout "$($items[0].Group) to stop"
        if ($ok) { Write-Host ''; Write-Ok "$($items[0].Group) stopped" } else { $failed = $true }
    }

    # The registry is parked last, once nothing pulls from it; whichever stack using it stops last parks it.
    $others = @(Get-RunningOtherStackPods | ForEach-Object { $_.metadata.namespace } | Select-Object -Unique)
    if ($others.Count -gt 0) {
        Write-Step 'Registry'
        Write-Ok "left running: $($others -join ', ') is running and pulls from it"
    } else {
        Stop-Registry
        Write-Host '    Waiting for the registry pod to terminate' -NoNewline
        $reg = @(Get-Workloads @($RegistryNamespace))
        if (Wait-Until { @($reg | Where-Object { -not (Test-WorkloadGone $_) }).Count -eq 0 } 120 'the registry to stop') { Write-Host '' } else { $failed = $true }
    }

    Write-Step 'Portfolio state'
    Show-GroupTable
    Write-Host '    PVCs, PVs, Secrets and Helm releases are untouched.'
    if ($failed) { return 1 }
    Write-Ok 'Portfolio parked'
    return 0
}

exit (Invoke-StopPortfolio)
