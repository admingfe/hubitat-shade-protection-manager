# Pushes apps\ShadeProtectionManager.groovy to the hub's Apps Code, after the tests pass.
#     powershell -ExecutionPolicy Bypass -File scripts\deploy.ps1
#
# Uses the hub's own web UI endpoints (the same ones Hubitat Package Manager uses; Hubitat does
# not document them):
#   GET  /hub2/userAppTypes      list app code, to find ours by name + namespace
#   GET  /app/ajax/code?id=N     current version number of that code
#   POST /app/ajax/update        id, version, source -> hub compiles it, returns status + version
#   POST /app/save               create the app code the first time
# Plain HTTP on the local network: the hub has no trusted certificate.
# Updating the code does not touch the installed app's settings or state; the hub uses the new
# code on the app's next run.

[CmdletBinding()]
param(
    [string]$HubHost = "192.168.7.147",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$appFile = Join-Path $repoRoot "apps\ShadeProtectionManager.groovy"
$appName = "Shade Protection Manager"
$appNamespace = "gfe"
$base = "http://$HubHost"

if (-not $SkipTests) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "test.ps1")
    if ($LASTEXITCODE -ne 0) { Write-Host "Tests failed; not deploying." -ForegroundColor Red; exit 1 }
}

$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession

# Hub login: the first local.env with HUBITAT_USERNAME, looking in this repo, then the shared
# C:\github_repos\gfe\hubitat\local.env, then the old lock manager repo copy (machines not yet moved).
$localEnv = @((Join-Path $repoRoot "local.env"), (Join-Path (Split-Path -Parent $repoRoot) "local.env"), (Join-Path (Split-Path -Parent $repoRoot) "hubitat-advanced-lockcodemanager\local.env")) |
    Where-Object { (Test-Path $_) -and (Select-String -Path $_ -Pattern '^HUBITAT_USERNAME=.+' -Quiet) } | Select-Object -First 1
if (-not $localEnv) { $localEnv = Join-Path $repoRoot "local.env" }
if (Test-Path $localEnv) {
    $vars = @{}
    Get-Content $localEnv | Where-Object { $_ -match '^\s*([A-Z0-9_]+)\s*=\s*(.*)$' } | ForEach-Object { $vars[$Matches[1]] = $Matches[2].Trim() }
    if ($vars["HUBITAT_USERNAME"]) {
        Invoke-WebRequest -UseBasicParsing -WebSession $session -Method Post -Uri "$base/login" `
            -Body @{ username = $vars["HUBITAT_USERNAME"]; password = $vars["HUBITAT_PASSWORD"]; submit = "Login" } | Out-Null
    }
}

function Find-AppCodeId {
    $types = Invoke-RestMethod -WebSession $session -Uri "$base/hub2/userAppTypes" -TimeoutSec 20
    $match = $types | Where-Object { $_.name -eq $appName -and $_.namespace -eq $appNamespace } | Select-Object -First 1
    if ($match) { return [int]$match.id }
    return $null
}

$source = [System.IO.File]::ReadAllText($appFile, [System.Text.Encoding]::UTF8)
$id = Find-AppCodeId

if (-not $id) {
    Write-Host "Creating '$appName' in Apps Code on $HubHost..." -ForegroundColor Cyan
    try {
        Invoke-WebRequest -UseBasicParsing -WebSession $session -Method Post -Uri "$base/app/save" -MaximumRedirection 0 `
            -Body @{ id = ""; version = ""; create = ""; source = $source } | Out-Null
    } catch {
        # The hub answers a successful create with a redirect to the editor page, which Windows
        # PowerShell 5.1 reports as an error. Whether it worked is checked by the lookup below.
    }
    $id = Find-AppCodeId
    if (-not $id) { Write-Host "Create did not produce the app code. The hub probably rejected the source; paste it into Apps Code once to see the error." -ForegroundColor Red; exit 1 }
    Write-Host "Created app code id $id." -ForegroundColor Green
    exit 0
}

$current = Invoke-RestMethod -WebSession $session -Uri "$base/app/ajax/code?id=$id" -TimeoutSec 20
Write-Host "Updating app code id $id (hub version $($current.version))..." -ForegroundColor Cyan
$result = Invoke-RestMethod -WebSession $session -Method Post -Uri "$base/app/ajax/update" -TimeoutSec 60 `
    -Body @{ id = $id; version = $current.version; source = $source }

if ($result.status -ne "success") {
    Write-Host "Hub rejected the code: $($result.errorMessage)" -ForegroundColor Red
    exit 1
}
Write-Host "Deployed. Hub version is now $($result.version)." -ForegroundColor Green

# Smoke test: render the read-only pages of every installed copy of the app on the hub.
# (windowPage is skipped: opening it needs a window id.)
# Right after an update the hub can briefly list no installed copies, so ask a few times.
$instances = @()
for ($try = 1; $try -le 5 -and $instances.Count -eq 0; $try++) {
    if ($try -gt 1) { Start-Sleep -Seconds 2 }
    $types = Invoke-RestMethod -WebSession $session -Uri "$base/hub2/userAppTypes" -TimeoutSec 20
    $instances = @(($types | Where-Object { $_.id -eq $id }).usedBy | Where-Object { $_ })
}
if ($instances.Count -eq 0) {
    Write-Host "WARNING: no installed copy of the app found on the hub, so no pages were checked." -ForegroundColor Yellow
    exit 0
}
$bad = 0
foreach ($inst in $instances) {
    foreach ($page in @("mainPage", "roomViewPage", "setupPage", "shadesPage", "planPage", "logPage", "settingsPage")) {
        $raw = (Invoke-WebRequest -UseBasicParsing -WebSession $session -Uri "$base/installedapp/configure/json/$($inst.id)/$page" -TimeoutSec 30).Content
        if ($raw -match 'Unexpected Error|No signature of method|"error"\s*:\s*"[^"]') {
            Write-Host "Page $page of app $($inst.id) fails to render on the hub." -ForegroundColor Red
            $bad++
        }
    }
}
if ($bad) { exit 1 }
Write-Host "Pages render on the hub for $($instances.Count) installed app(s)." -ForegroundColor Green
