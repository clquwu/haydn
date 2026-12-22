param(
    [switch]$LiveCheck,
    [string[]]$RelayOrigins = @(),
    [string[]]$SpaceOrigins = @()
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$nodes = @('primary-fi-hetzner', 'backup-at-netcup', 'backup-pl-ovh')
$failures = @()

foreach ($node in $nodes) {
    $dir = Join-Path $root $node
    foreach ($req in @('docker-compose.yml', 'Caddyfile', '.env.example')) {
        $p = Join-Path $dir $req
        if (-not (Test-Path $p)) {
            $failures += "Missing $node/$req"
        }
    }
    $compose = Get-Content -Raw (Join-Path $dir 'docker-compose.yml')
    if ($compose -notmatch 'driver:\s*none') {
        $failures += "$node docker-compose.yml missing logging driver: none"
    }
    if ($compose -match 'change-me|haydn_sfu_dev|dev-secret') {
        $failures += "$node docker-compose.yml contains weak hardcoded fallback secret"
    }
    if ($compose -notmatch '\?\s*set ') {
        $failures += "$node docker-compose.yml missing required secret guards (:?)"
    }
    if ($compose -notmatch 'no-new-privileges:true') {
        $failures += "$node docker-compose.yml missing no-new-privileges:true"
    }
    if ($compose -notmatch 'read_only:\s*true') {
        $failures += "$node docker-compose.yml missing read_only: true"
    }
    $caddy = Get-Content -Raw (Join-Path $dir 'Caddyfile')
    if ($caddy -notmatch 'output discard') {
        $failures += "$node Caddyfile missing log output discard"
    }
    if ($compose -match '--enable-mainnet-anchor-broadcast' -and $compose -notmatch '#\s*-\s*"--enable-mainnet-anchor-broadcast"') {
        $failures += "$node has --enable-mainnet-anchor-broadcast uncommented by default"
    }
}

if ($LiveCheck) {
    foreach ($url in $RelayOrigins) {
        $r = Invoke-WebRequest -UseBasicParsing "$($url.TrimEnd('/'))/v1/health" -TimeoutSec 5
        if ($r.StatusCode -ne 200) { $failures += "Relay health failed: $url" }
    }
    foreach ($url in $SpaceOrigins) {
        $s = Invoke-WebRequest -UseBasicParsing "$($url.TrimEnd('/'))/v1/health" -TimeoutSec 5
        if ($s.StatusCode -ne 200) { $failures += "Space health failed: $url" }
    }
}

if ($failures.Count -gt 0) {
    Write-Error ("EU Trio validation failed:`n" + ($failures -join "`n"))
    exit 1
}

Write-Output "PASS: All 3 EU Trio production bundles validated (zero weak secrets, no-log enforced, mainnet opt-in disabled by default)."
