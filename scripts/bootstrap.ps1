# Checkout-and-go bootstrap for hubitat-shade-protection-manager (Going Fast Enough).
#
# After cloning, run once (safe to re-run any time):
#     powershell -ExecutionPolicy Bypass -File scripts\bootstrap.ps1
#
#   1. Java 11 + Groovy 2.5 for the tests (winget)
#   2. Git hooks: pre-commit runs the tests
#   3. Claude Code project memory -> .claude-memory/, then dev-practices
#   4. Hub login check (local.env here, or the lock manager repo's)

[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$repoRoot = (Get-Item (Split-Path -Parent $PSScriptRoot)).FullName
Push-Location $repoRoot
try {
    Write-Host "=== hubitat-shade-protection-manager bootstrap ===" -ForegroundColor Cyan

    Write-Host "[1/4] Java 11 and Groovy 2.5..." -ForegroundColor Cyan
    $jdk = Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory -Filter "jdk-11*" -ErrorAction SilentlyContinue
    if (-not $jdk) {
        winget install --id EclipseAdoptium.Temurin.11.JDK -e --silent --accept-source-agreements --accept-package-agreements
    } else { Write-Host "Java 11: present" }
    $groovy = @("C:\Program Files (x86)\Groovy\bin\groovy.bat", "C:\Program Files\Groovy\bin\groovy.bat") | Where-Object { Test-Path $_ }
    if (-not $groovy) {
        winget install --id Apache.Groovy.2 -e --silent --accept-source-agreements --accept-package-agreements
    } else { Write-Host "Groovy 2.5: present" }

    Write-Host "[2/4] Git hooks..." -ForegroundColor Cyan
    git config core.hooksPath scripts/git-hooks
    if ((git config core.hooksPath) -ne "scripts/git-hooks") { Write-Host "core.hooksPath did not stick." -ForegroundColor Red; exit 1 }
    Write-Host "pre-commit hook active"
    # Push as admingfe from this repo only; jonathan-c213 stays the active gh account elsewhere.
    # The empty value resets the global gh helper for this repo. '""' is how Windows PowerShell 5.1
    # passes an empty argument to a native program; a bare "" is silently dropped.
    $helper = "!sh " + ((Join-Path $repoRoot "scripts\git-credential-admingfe.sh") -replace '\\', '/')
    git config --local --unset-all credential.https://github.com.helper 2>$null
    git config --local credential.https://github.com.helper '""'
    git config --local --add credential.https://github.com.helper $helper
    # Public repo: commits are anonymous, made as admingfe with its GitHub noreply address.
    git config --local user.name "admingfe"
    git config --local user.email "363408509+admingfe@users.noreply.github.com"
    if (-not (gh auth token -u admingfe 2>$null)) { Write-Host "WARNING: gh has no admingfe login. Run: gh auth login (as admingfe), then gh auth switch -u jonathan-c213" -ForegroundColor Yellow }
    else { Write-Host "git: this repo pushes as admingfe" }

    Write-Host "[3/4] Claude Code project memory..." -ForegroundColor Cyan
    $repoMemory = Join-Path $repoRoot ".claude-memory"
    if (-not (Test-Path $repoMemory)) { New-Item -ItemType Directory -Path $repoMemory | Out-Null }
    $projectKey = ($repoRoot -replace '[^A-Za-z0-9]', '-')
    $projectKey = $projectKey.Substring(0, 1).ToLower() + $projectKey.Substring(1)
    $memoryDir = Join-Path $env:USERPROFILE ".claude\projects\$projectKey\memory"
    $item = Get-Item $memoryDir -ErrorAction SilentlyContinue
    if ($item -and $item.LinkType -eq "Junction") {
        Write-Host "memory: already linked -> $($item.Target)"
    } elseif ($item -and (Get-ChildItem $memoryDir -Force | Measure-Object).Count -gt 0) {
        Write-Host "WARNING: $memoryDir already holds files. Move them into .claude-memory\ and re-run." -ForegroundColor Yellow
    } else {
        if ($item) { Remove-Item $memoryDir -Force }
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $memoryDir) | Out-Null
        New-Item -ItemType Junction -Path $memoryDir -Target $repoMemory | Out-Null
        Write-Host "memory: linked $memoryDir -> $repoMemory"
    }
    $devPractices = "C:\github_repos\dev-practices"
    if (-not (Test-Path $devPractices)) {
        git clone https://github.com/jonathan-c213/dev-practices.git $devPractices
    } else {
        git -C $devPractices pull --ff-only --quiet
    }
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $devPractices "scripts\install.ps1")
    if ($LASTEXITCODE -ne 0) { Write-Host "WARNING: dev-practices install failed." -ForegroundColor Yellow }

    Write-Host "[4/4] Hub credentials..." -ForegroundColor Cyan
    if (Test-Path (Join-Path $repoRoot "local.env")) { Write-Host "local.env: present" }
    elseif (Test-Path (Join-Path (Split-Path -Parent $repoRoot) "hubitat-advanced-lockcodemanager\local.env")) { Write-Host "local.env: using the lock manager repo's hub login" }
    else { Write-Host "local.env: none. Deploy needs the hub login; see docs\development.md" -ForegroundColor Yellow }

    Write-Host "=== bootstrap complete ===" -ForegroundColor Green
    Write-Host "Verify: powershell -File scripts\test.ps1"
} finally {
    Pop-Location
}
