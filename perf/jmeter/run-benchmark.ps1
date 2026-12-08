[CmdletBinding()]
param(
    [string]$JMeterBat,
    [uri]$BaseUrl = 'http://127.0.0.1:8080',
    [ValidateRange(1, 2147483647)][int]$Threads,
    [ValidateRange(1, 2147483647)][int]$Loops,
    [ValidateRange(0, 2147483647)][int]$RampUp,
    [string]$OutDir = (Join-Path ([IO.Path]::GetTempPath()) 'delivery-jmeter'),
    [switch]$RateLimit
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

if (!$BaseUrl.IsAbsoluteUri -or $BaseUrl.Scheme -notin @('http', 'https') -or
    $BaseUrl.AbsolutePath -ne '/' -or $BaseUrl.Query -or $BaseUrl.Fragment -or $BaseUrl.UserInfo) {
    throw 'BaseUrl must be an HTTP(S) origin, for example http://127.0.0.1:8080.'
}
if (!$JMeterBat) {
    $JMeterBat = (Get-Command -Name jmeter.bat,jmeter -CommandType Application -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty Source)
}
if (!$JMeterBat) { throw 'Install Apache JMeter 5.6 and set -JMeterBat or add its bin directory to PATH.' }
if (!$PSBoundParameters.ContainsKey('Threads')) { $Threads = if ($RateLimit) { 100 } else { 20 } }
if (!$PSBoundParameters.ContainsKey('Loops')) { $Loops = if ($RateLimit) { 3 } else { 10 } }
if (!$PSBoundParameters.ContainsKey('RampUp')) { $RampUp = if ($RateLimit) { 0 } else { 5 } }

$required = @('STAFF_USER', 'STAFF_PASSWORD')
if (!$RateLimit) {
    $required += 'OPERATOR_USER', 'RECIPIENT_PHONE'
    if (!$env:RECIPIENT_OTP_FILE) { $required += 'RECIPIENT_OTP' }
}
foreach ($name in $required) {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) {
        throw "Set the process environment variable $name for the isolated demo environment."
    }
}

$api = $BaseUrl.GetLeftPart([UriPartial]::Authority) + '/api/v1'
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
function Invoke-BenchmarkApi {
    param([string]$Path, [string]$Method = 'Get', [hashtable]$Headers = @{}, [string]$Body)
    $Headers['X-Trace-Id'] = [guid]::NewGuid().ToString()
    $request = @{
        Uri = $api + $Path
        Method = $Method
        WebSession = $session
        Headers = $Headers
        TimeoutSec = 30
    }
    if ($PSBoundParameters.ContainsKey('Body')) {
        $request.ContentType = 'application/json; charset=utf-8'
        $request.Body = [Text.Encoding]::UTF8.GetBytes($Body)
    }
    Invoke-RestMethod @request
}

function Save-Metrics([string]$Name) {
    $snapshot = Invoke-BenchmarkApi '/staff/governance/metrics'
    ConvertTo-Json -InputObject $snapshot -Depth 20 |
        Set-Content -LiteralPath (Join-Path $runDir "$Name.json") -Encoding UTF8
    $snapshot
}

function Measure-Samples([string]$Label, [object[]]$Samples) {
    $elapsed = @($Samples | ForEach-Object { [long]$_.elapsed } | Sort-Object)
    $window = $Samples | ForEach-Object {
        $start = [long]$_.timeStamp
        [pscustomobject]@{ Start = $start; End = $start + [long]$_.elapsed }
    }
    $first = ($window | Measure-Object -Property Start -Minimum).Minimum
    $last = ($window | Measure-Object -Property End -Maximum).Maximum
    $count = $Samples.Count
    $errors = @($Samples | Where-Object { $_.success -ne 'true' -or
        ($_.responseCode -notmatch '^2\d\d$' -and (!$RateLimit -or $_.responseCode -ne '429')) }).Count
    [pscustomobject][ordered]@{
        Interface = $Label
        TotalSamples = $count
        'Throughput(QPS)' = if ($last -gt $first) { [math]::Round(1000 * $count / ($last - $first), 2) } else { $null }
        'Avg(ms)' = [math]::Round(($elapsed | Measure-Object -Average).Average, 2)
        'P95(ms)' = $elapsed[[int][math]::Ceiling(0.95 * $count) - 1]
        'P99(ms)' = $elapsed[[int][math]::Ceiling(0.99 * $count) - 1]
        'ErrorRate(%)' = [math]::Round(100 * $errors / $count, 6)
        Http429Count = @($Samples | Where-Object responseCode -eq '429').Count
        Http5xxCount = @($Samples | Where-Object responseCode -match '^5\d\d$').Count
    }
}

$runDir = Join-Path $OutDir ('{0}-{1}' -f (Get-Date -Format 'yyyyMMdd-HHmmss'), [guid]::NewGuid().ToString('N').Substring(0, 8))
$runDir = (New-Item -ItemType Directory -Path $runDir -Force).FullName
Write-Host "Output: $runDir"
$csrf = Invoke-BenchmarkApi '/auth/csrf'
$login = @{ loginName = $env:STAFF_USER; password = $env:STAFF_PASSWORD } | ConvertTo-Json -Compress
$account = Invoke-BenchmarkApi '/employee-auth/login' 'Post' @{ $csrf.headerName = $csrf.token } $login
if ($account.mustChangePassword) { throw 'The demo employee must change its temporary password first.' }

$before = Save-Metrics 'metrics-before'
$file = if ($RateLimit) { 'delivery-rate-limit-verify.jmx' } else { 'delivery-core-benchmark.jmx' }
$jtl = Join-Path $runDir 'result.jtl'
$arguments = @(
    '-n', '-t', (Join-Path $PSScriptRoot $file), '-l', $jtl, '-e', '-o', (Join-Path $runDir 'report'),
    '-j', (Join-Path $runDir 'jmeter.log'),
    "-JHOST=$($BaseUrl.DnsSafeHost)", "-JPORT=$($BaseUrl.Port)", "-JPROTOCOL=$($BaseUrl.Scheme)",
    "-JTHREADS=$Threads", "-JLOOPS=$Loops", "-JRAMP_UP=$RampUp",
    '-Jjmeter.save.saveservice.output_format=csv', '-Jjmeter.save.saveservice.default_delimiter=,',
    '-Jjmeter.save.saveservice.print_field_names=true', '-Jjmeter.save.saveservice.timestamp_format=ms',
    '-Jsampleresult.timestamp.start=true'
)
if ($env:NETWORK_CODE) { $arguments += "-JNETWORK_CODE=$env:NETWORK_CODE" }

try {
    if (!$RateLimit) {
        # 冷启动预热：历史 result.jtl 归因显示长尾全部落在开跑前 6 个请求
        # （1309/1192/945/699/437/189ms 衰减曲线，JIT+连接池+首写锁预热），
        # 稳态 P95 仅 76ms。预热样本不计入指标，门禁只考核稳态（审查报告 R1）。
        $warmJtl = Join-Path $runDir 'warmup.jtl'
        $warmArguments = @(
            '-n', '-t', (Join-Path $PSScriptRoot $file), '-l', $warmJtl,
            '-j', (Join-Path $runDir 'jmeter-warmup.log'),
            "-JHOST=$($BaseUrl.DnsSafeHost)", "-JPORT=$($BaseUrl.Port)", "-JPROTOCOL=$($BaseUrl.Scheme)",
            '-JTHREADS=4', '-JLOOPS=3', '-JRAMP_UP=2',
            '-Jjmeter.save.saveservice.output_format=csv', '-Jjmeter.save.saveservice.default_delimiter=,',
            '-Jjmeter.save.saveservice.print_field_names=true', '-Jjmeter.save.saveservice.timestamp_format=ms',
            '-Jsampleresult.timestamp.start=true'
        )
        if ($env:NETWORK_CODE) { $warmArguments += "-JNETWORK_CODE=$env:NETWORK_CODE" }
        & $JMeterBat @warmArguments
        if ($LASTEXITCODE -ne 0) { throw "JMeter warmup exited with code $LASTEXITCODE. See $runDir." }
        Write-Host 'Warmup complete (samples excluded from metrics).'
    }
    & $JMeterBat @arguments
    $exitCode = $LASTEXITCODE
} finally {
    $after = Save-Metrics 'metrics-after'
    Write-Host 'Governance metrics (before / after)'
    ConvertTo-Json -InputObject ([ordered]@{ Before = $before; After = $after }) -Depth 20
}
if ($exitCode -ne 0) { throw "JMeter exited with code $exitCode. See $runDir." }

$rows = @(Import-Csv -LiteralPath $jtl -Delimiter ',')
$labels = @(if ($RateLimit) { 'settlement' } else { 'inbound', 'tracking', 'settlement' })
$work = @($rows | Where-Object { $_.label -in $labels })
$expected = [long]$Threads * $Loops
$summary = foreach ($label in $labels) {
    $samples = @($work | Where-Object label -eq $label)
    if ($samples.Count -gt 0) { Measure-Samples $label $samples }
}
if ($work.Count -gt 0) {
    $summary = @($summary) + (Measure-Samples 'Total' $work)
    $summary | Export-Csv -LiteralPath (Join-Path $runDir 'summary.csv') -NoTypeInformation -Encoding UTF8
    $summary | Format-Table -AutoSize
}
if ($work.Count -ne $expected * $labels.Count -or
    @($summary | Where-Object { $_.Interface -ne 'Total' -and $_.TotalSamples -ne $expected }).Count -gt 0 -or
    @($rows | Where-Object { $_.label -like 'setup:*' -and $_.success -ne 'true' }).Count -gt 0) {
    throw "Incomplete run or failed setup. See $runDir."
}
if ($RateLimit) {
    $verdict = @($rows | Where-Object label -eq 'verify: Sentinel spike')
    if ($verdict.Count -ne 1 -or $verdict[0].success -ne 'true') {
        throw "Spike verification failed. See $runDir."
    }
}
$total = $summary[-1]
if (!$RateLimit -and @($work | Where-Object { $_.success -ne 'true' -or $_.responseCode -notmatch '^2\d\d$' }).Count -gt 0) {
    throw "The core run had HTTP or sampler errors. See $runDir."
}
if (!$RateLimit) {
    # 逐链路门禁：任何单链路 P99 >= 500ms 或错误率 > 0 都判失败，
    # 不再允许全局 Total P99 掩盖单链路长尾（审查报告 R1）。
    foreach ($row in $summary) {
        if ($row.'P99(ms)' -ge 500) { throw "P99 for $($row.Interface) reached or exceeded 500 ms. See $runDir." }
        if ([double]$row.'ErrorRate(%)' -gt 0) { throw "Error rate for $($row.Interface) is above zero. See $runDir." }
    }
}
