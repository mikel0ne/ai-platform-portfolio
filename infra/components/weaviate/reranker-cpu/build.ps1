param([string]$Tag = '1.0.0', [switch]$Push)

$ErrorActionPreference = 'Stop'
$ctx = Join-Path ([IO.Path]::GetTempPath()) 'weaviate-reranker-cpu-build'
New-Item -ItemType Directory -Force $ctx | Out-Null
Copy-Item (Join-Path $PSScriptRoot 'Dockerfile'), (Join-Path $PSScriptRoot 'build.sh'), (Join-Path $PSScriptRoot 'requirements.lock') $ctx -Force
# wsl splits paths with spaces into several arguments, so build from a copy under %TEMP%.
$wslDir = '/mnt/' + $ctx.Substring(0, 1).ToLower() + ($ctx.Substring(2) -replace '\\', '/').TrimEnd('/')
$pushFlag = if ($Push) { '1' } else { '0' }
wsl -d rancher-desktop -e env "TAG=$Tag" "PUSH=$pushFlag" sh "$wslDir/build.sh"
if ($LASTEXITCODE -ne 0) { throw "Build failed with exit code $LASTEXITCODE" }
