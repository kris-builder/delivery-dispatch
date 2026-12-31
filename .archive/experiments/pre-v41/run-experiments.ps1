<#
.SYNOPSIS
Runs all 6 reproducible concurrency & performance experiments against real MySQL 8.4.13 and Redis 7 (Testcontainers).

.DESCRIPTION
Executes PerformanceExperimentRunner (Scenarios 1, 2, 3, 4A Redis ON, 4C Redis outage fallback, 5, 6)
and PerformanceExperimentRedisOffRunner (Scenario 4B Redis OFF baseline), then writes a BOM-free UTF-8
merged JSON artifact with exact measured metrics (zero fabricated values).
#>
[CmdletBinding()]
param(
    [string]$OutDir = (Join-Path ([IO.Path]::GetTempPath()) 'delivery-perf-experiments'),
    [string]$JavaHome
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$mvnw = Join-Path $repoRoot 'delivery\mvnw.cmd'
$pom = Join-Path $repoRoot 'delivery\pom.xml'

function Test-Java21([string]$HomeDir) {
    if ([string]::IsNullOrWhiteSpace($HomeDir)) { return $false }
    $exe = Join-Path $HomeDir 'bin\java.exe'
    $releaseFile = Join-Path $HomeDir 'release'
    if (-not (Test-Path $exe)) { return $false }
    if (Test-Path $releaseFile) {
        $match = Select-String -LiteralPath $releaseFile -Pattern '^JAVA_VERSION="(\d+)' | Select-Object -First 1
        if ($match) {
            return ([int]$match.Matches[0].Groups[1].Value) -ge 21
        }
    }
    return $false
}

if ($JavaHome) {
    if (-not (Test-Java21 $JavaHome)) {
        throw "Specified -JavaHome does not contain Java 21+: $JavaHome"
    }
    $env:JAVA_HOME = $JavaHome
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
} elseif (-not (Test-Java21 $env:JAVA_HOME)) {
    $candidates = New-Object System.Collections.Generic.List[string]
    $javaCmd = Get-Command java -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($javaCmd) {
        $candidates.Add((Split-Path (Split-Path $javaCmd.Source -Parent) -Parent))
    }
    $correttoRoot = Join-Path $repoRoot '.archive\toolchain\corretto21'
    if (Test-Path $correttoRoot) {
        Get-ChildItem -LiteralPath $correttoRoot -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { $candidates.Add($_.FullName) }
    }
    $found = $false
    foreach ($candidate in $candidates) {
        if (Test-Java21 $candidate) {
            $env:JAVA_HOME = $candidate
            $env:Path = "$env:JAVA_HOME\bin;$env:Path"
            $found = $true
            break
        }
    }
    if (-not $found) {
        throw "Java 21+ is required to run experiments. Set JAVA_HOME or pass -JavaHome <path-to-jdk21>."
    }
}

$runDir = Join-Path $OutDir (Get-Date -Format 'yyyyMMdd-HHmmss')
New-Item -ItemType Directory -Path $runDir -Force | Out-Null
$onFile = Join-Path $runDir 'redis-on.json'
$offFile = Join-Path $runDir 'redis-off.json'
$mergedFile = Join-Path $runDir 'merged-results.json'

Write-Host "Running 6-scenario real MySQL 8.4.13 + Redis 7 experiments -> $runDir"
$prevOn = $env:PERF_OUTPUT_ON
$prevOff = $env:PERF_OUTPUT_OFF
try {
    # Pass file paths via environment variables so paths containing spaces never break mvnw.cmd argument quoting.
    $env:PERF_OUTPUT_ON = $onFile
    $env:PERF_OUTPUT_OFF = $offFile
    & $mvnw -f $pom test "-Dtest=PerformanceExperimentRunner,PerformanceExperimentRedisOffRunner"
    if ($LASTEXITCODE -ne 0) {
        throw "Experiment runner failed with exit code $LASTEXITCODE."
    }
} finally {
    $env:PERF_OUTPUT_ON = $prevOn
    $env:PERF_OUTPUT_OFF = $prevOff
}

$onData = Get-Content -LiteralPath $onFile -Raw -Encoding UTF8 | ConvertFrom-Json
$offData = Get-Content -LiteralPath $offFile -Raw -Encoding UTF8 | ConvertFrom-Json

$javaVerLine = 'unknown'
$releasePath = Join-Path $env:JAVA_HOME 'release'
if (Test-Path $releasePath) {
    $verMatch = Select-String -LiteralPath $releasePath -Pattern '^JAVA_VERSION=' | Select-Object -First 1
    if ($verMatch) {
        $javaVerLine = $verMatch.Line
    }
}

$merged = [ordered]@{
    executedAt = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
    hostOs = [Environment]::OSVersion.VersionString
    cpuLogicalCores = [Environment]::ProcessorCount
    javaVersion = $javaVerLine
    mysqlImage = 'mysql:8.4.13'
    redisImage = 'redis:7-alpine'
    scenarios = [ordered]@{
        scenario1_batchInboundScan = $onData.scenario1_batchInboundScan
        scenario2_sameWaybillConcurrentPickup = $onData.scenario2_sameWaybillConcurrentPickup
        scenario3_duplicateDelivery = $onData.scenario3_duplicateDelivery
        scenario4a_redisCacheOn = $onData.scenario4a_redisCacheOn
        scenario4b_redisCacheOff = $offData.scenario4b_redisCacheOff
        scenario4c_redisOutageFallback = $onData.scenario4c_redisOutageFallback
        scenario5_duplicateMessageRedelivery = $onData.scenario5_duplicateMessageRedelivery
        scenario6_serviceFaultRecovery = $onData.scenario6_serviceFaultRecovery
    }
}

$jsonText = $merged | ConvertTo-Json -Depth 12
[IO.File]::WriteAllText($mergedFile, $jsonText, [Text.UTF8Encoding]::new($false))
Write-Host "Merged real measurements written to: $mergedFile"
Write-Output $jsonText
