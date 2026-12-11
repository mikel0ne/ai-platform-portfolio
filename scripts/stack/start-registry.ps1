param()
. "$PSScriptRoot\common.ps1"

if (-not (Confirm-Rancher)) { exit 1 }
if (-not (Start-Registry)) { exit 1 }
exit 0
