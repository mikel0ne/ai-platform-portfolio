# =============================================================================
# create-secrets.ps1
# =============================================================================
# Creates a Kubernetes Secret from a local .env file.
# The .env file must never be committed (it is gitignored).
#
# Usage:
#   .\infra\scripts\create-secrets.ps1 -Namespace my-namespace -SecretName my-secret -EnvFile .env
#
# .env format:
#   DB_PASSWORD=<value>
#   API_KEY=<value>
# =============================================================================
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$Namespace,

    [Parameter(Mandatory = $true)]
    [string]$SecretName,

    [Parameter(Mandatory = $false)]
    [string]$EnvFile = ".env",

    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

# ── Validation ────────────────────────────────────────────────────────────────
if (-not (Test-Path $EnvFile)) {
    Write-Error "File '$EnvFile' not found. Create it from infra/.env.local.example and fill in the values."
    exit 1
}

if (-not (Get-Command kubectl -ErrorAction SilentlyContinue)) {
    Write-Error "kubectl is not on PATH."
    exit 1
}

# ── Read .env ─────────────────────────────────────────────────────────────────
$data = [System.Collections.Specialized.OrderedDictionary]::new([System.StringComparer]::Ordinal)

$lineNumber = 0
foreach ($line in Get-Content $EnvFile -Encoding UTF8) {
    $lineNumber++
    # Skip blank lines and comments
    if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith("#")) {
        continue
    }

    if ($line -notmatch "^([A-Za-z_][A-Za-z0-9_]*)=(.*)$") {
        Write-Warning "Line $lineNumber skipped (invalid format)"
        continue
    }

    $key   = $Matches[1]
    $value = $Matches[2].Trim('"').Trim("'")

    if ($data.Contains($key)) {
        Write-Error "Line $lineNumber repeats the key '$key'."
        exit 1
    }
    $data[$key] = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($value))
    Write-Host "  + $key" -ForegroundColor DarkGray
}

if ($data.Count -eq 0) {
    Write-Error "File '$EnvFile' contains no valid variable."
    exit 1
}

# ── Make sure the namespace exists ────────────────────────────────────────────
$nsExists = kubectl get namespace $Namespace --ignore-not-found 2>$null
if (-not $nsExists) {
    Write-Host "Namespace '$Namespace' does not exist, creating it..." -ForegroundColor Yellow
    if (-not $DryRun) {
        kubectl create namespace $Namespace | Out-Null
    }
}

# ── Apply the Secret ──────────────────────────────────────────────────────────
Write-Host ""
Write-Host "Creating/updating Secret '$SecretName' in namespace '$Namespace'..." -ForegroundColor Cyan

# Sent on stdin: as arguments the values would show up in the process list.
$manifest = [ordered]@{
    apiVersion = "v1"
    kind       = "Secret"
    metadata   = [ordered]@{ name = $SecretName; namespace = $Namespace }
    type       = "Opaque"
    data       = $data
} | ConvertTo-Json -Depth 3

if ($DryRun) {
    Write-Host "[DRY-RUN] Would apply Secret '$SecretName' with keys: $($data.Keys -join ', ')" -ForegroundColor Yellow
} else {
    $manifest | kubectl apply -f -
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Could not apply the Secret."
        exit 1
    }

    Write-Host "[ok] Secret '$SecretName' created/updated." -ForegroundColor Green
}

Write-Host ""
Write-Host "Check with: kubectl get secret $SecretName -n $Namespace" -ForegroundColor DarkGray
