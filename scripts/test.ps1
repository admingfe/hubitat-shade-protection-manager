# Runs the app's tests with local Groovy 2.5 (close to the Groovy 2.4 the hub runs).
#     powershell -ExecutionPolicy Bypass -File scripts\test.ps1
# Exit code 0 = all passed. The pre-commit hook runs this.

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot

if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $jdk = Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory -Filter "jdk-11*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $jdk) { Write-Host "No JDK 11 found. Run scripts\bootstrap.ps1." -ForegroundColor Red; exit 1 }
    $env:JAVA_HOME = $jdk.FullName
}

$groovy = @("C:\Program Files (x86)\Groovy\bin\groovy.bat", "C:\Program Files\Groovy\bin\groovy.bat") | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $groovy) { Write-Host "Groovy 2.5 not found. Run scripts\bootstrap.ps1." -ForegroundColor Red; exit 1 }

& $groovy (Join-Path $repoRoot "tests\run-tests.groovy") (Join-Path $repoRoot "apps\ShadeProtectionManager.groovy")
exit $LASTEXITCODE
