# One-click local profile startup script for JN Harness.
param(
    [int]$Port = 8080,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$projectRoot = Split-Path -Parent $PSScriptRoot

function Test-Jdk21 {
    param([string]$HomePath)
    if (-not $HomePath) { return $false }
    $javaExe = Join-Path $HomePath 'bin\java.exe'
    if (-not (Test-Path $javaExe)) { return $false }
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = (& $javaExe -version 2>&1 | Out-String)
    } finally {
        $ErrorActionPreference = $previous
    }
    return ($output -match '"21\.')
}

function Resolve-Jdk21 {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += 'C:\Java\jdk21'
    $candidates += 'C:\Program Files\Java\jdk-21'
    foreach ($root in @('C:\Java', 'C:\Program Files\Java')) {
        if (Test-Path $root) {
            $candidates += Get-ChildItem -Path $root -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '21' } | ForEach-Object { $_.FullName }
        }
    }
    foreach ($candidate in $candidates) {
        if (Test-Jdk21 -HomePath $candidate) { return $candidate }
    }
    throw 'JDK 21 not found. Install JDK 21 and set JAVA_HOME to its installation directory.'
}

$jdkHome = Resolve-Jdk21
$env:JAVA_HOME = $jdkHome
$javaExe = Join-Path $jdkHome 'bin\java.exe'
Write-Host "[start-local] JAVA_HOME=$jdkHome"

Push-Location (Join-Path $projectRoot 'backend')
try {
    if (-not $SkipBuild) {
        Write-Host '[start-local] Building (mvn -q -DskipTests package)...'
        $previous = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & mvn -q -DskipTests package
            $buildExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $previous
        }
        if ($buildExit -ne 0) { throw "Build failed with exit code $buildExit" }
    }
    $jar = Join-Path $projectRoot 'backend\harness-app\target\harness-app-1.0.0-SNAPSHOT.jar'
    if (-not (Test-Path $jar)) { throw "Executable jar not found: $jar" }
    Write-Host "[start-local] Starting local profile on port $Port"
    Write-Host "[start-local] Health check: http://localhost:$Port/actuator/health"
    Write-Host '[start-local] Agent execution API: POST /api/agents/executions'
    $javaArgs = @(
        '-Dstdout.encoding=UTF-8',
        '-Dstderr.encoding=UTF-8',
        '-jar', $jar,
        '--spring.profiles.active=local',
        "--server.port=$Port"
    )
    & $javaExe @javaArgs
    if ($LASTEXITCODE -ne 0) { throw "Application exited with code $LASTEXITCODE" }
} finally {
    Pop-Location
}
