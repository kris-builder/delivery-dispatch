param(
    [int]$MysqlPort = 33349,
    [int]$ApiPort = 8814,
    [int]$WebPort = 5514,
    [string]$MysqlBaseDir
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/use-local-tools.ps1"
$logs = Join-Path $root "logs/ps04-$WebPort"
Write-Output "E2E logs in $logs"
if (!$env:PS04_PLAYWRIGHT -and (Test-Path -LiteralPath "$root/logs/ui-acceptance-tools/node_modules/playwright/index.mjs")) {
    $playwright = "$root/logs/ui-acceptance-tools/node_modules/playwright/index.mjs"
} else {
    $playwright = $env:PS04_PLAYWRIGHT
}
New-Item -ItemType Directory -Path $logs -Force | Out-Null
$javaCommand = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }
$java = Get-Command $javaCommand
$node = Get-Command node.exe
$jar = Join-Path $root 'delivery/target/delivery-0.0.1-SNAPSHOT.jar'
if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'Package the backend before running E2E.' }

function Wait-Http($url, $process) {
    for ($attempt = 0; $attempt -lt 180; $attempt++) {
        if ($process.HasExited) { throw "Service exited with $($process.ExitCode) before $url" }
        try {
            if ((Invoke-WebRequest -Uri $url -TimeoutSec 2).StatusCode -eq 200) { return }
        } catch { }
        Start-Sleep -Seconds 1
    }
    throw "Service readiness timed out for $url"
}

$settings = @{
    PS04_PLAYWRIGHT = $playwright
    PS04_ORIGIN = "http://127.0.0.1:$WebPort"
    PS04_MYSQL_CONTAINER = $null
    PS04_MYSQL_CLIENT = $env:PS04_MYSQL_CLIENT
    REDIS_HOST_PORT = $env:REDIS_HOST_PORT
    PS04_MYSQL_PORT = "$MysqlPort"
    DELIVERY_API_PORT = "$ApiPort"
    MYSQL_HOST_PORT = "$MysqlPort"
    MYSQL_DATABASE = 'ps04'
    MYSQL_USER = 'ps04'
    MYSQL_PASSWORD = 'ps04-local'
    DELIVERY_DEMO_TEMPORARY_PASSWORD = 'Ps04-Temporary-2026!'
}
$previous = @{}
$container = $null
$redis = $null
$native = $null
$spring = $null
$vite = $null
Push-Location $root
try {
    foreach ($name in $settings.Keys) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Process')
    }

    if ($MysqlBaseDir) {
        $base = (Resolve-Path -LiteralPath $MysqlBaseDir).Path
        $data = Join-Path $logs "ps04-native-data-$PID"
        $mysql = Join-Path $base 'bin/mysql.exe'
        $previous['PS04_MYSQL_CLIENT'] = $env:PS04_MYSQL_CLIENT
        $env:PS04_MYSQL_CLIENT = $mysql
        & "$base/bin/mysqld.exe" --no-defaults --initialize-insecure "--basedir=$base" "--datadir=$data" `
            *> "$logs/ps04-native-mysql-init.log"
        if ($LASTEXITCODE) { throw 'MySQL initialized unsuccessfully. See ps04-native-mysql-init.log.' }
        $native = Start-Process -FilePath "$base/bin/mysqld.exe" -ArgumentList @(
            '--no-defaults', '--console', ('"--basedir={0}"' -f $base), ('"--datadir={0}"' -f $data),
            "--port=$MysqlPort", '--bind-address=127.0.0.1', '--mysqlx=OFF',
            '--default-time-zone=+08:00', '--innodb-use-native-aio=OFF'
        ) -WindowStyle Hidden -PassThru -RedirectStandardOutput "$logs/ps04-native-mysql.log" `
            -RedirectStandardError "$logs/ps04-native-mysql-error.log"
        for ($attempt = 0; $attempt -lt 60; $attempt++) {
            if ($native.HasExited) { throw 'MySQL exited. See ps04-native-mysql-error.log.' }
            & $mysql --host=127.0.0.1 "--port=$MysqlPort" --user=root '--execute=SELECT 1' `
                *> "$logs/ps04-mysql-readiness.log"
            if ($LASTEXITCODE -eq 0) { break }
            Start-Sleep -Seconds 1
        }
        if ($LASTEXITCODE) { throw 'MySQL TCP readiness timed out.' }
        & $mysql --host=127.0.0.1 "--port=$MysqlPort" --user=root `
            "--execute=CREATE DATABASE ps04; CREATE USER 'ps04'@'localhost' IDENTIFIED BY 'ps04-local'; GRANT ALL ON ps04.* TO 'ps04'@'localhost';" `
            *> "$logs/ps04-native-mysql-schema.log"
        if ($LASTEXITCODE) { throw 'Failed to create the isolated MySQL schema.' }
    } else {
        docker run -d --rm --name "dd-ps04-e2e-$PID" -p "127.0.0.1:${MysqlPort}:3306" `
            -e MYSQL_ROOT_PASSWORD=ps04-test-root -e MYSQL_DATABASE=ps04 -e MYSQL_USER=ps04 -e MYSQL_PASSWORD=ps04-local `
            mysql:8.4.13 --default-time-zone=+08:00 --innodb-use-native-aio=OFF `
            1> "$logs/ps04-mysql-start.log" 2> "$logs/ps04-mysql-start-error.log"
        $containerId = Get-Content -LiteralPath "$logs/ps04-mysql-start.log" -Raw
        if ($containerId -match '^([0-9a-f]{64})\s*$') { $container = $Matches[1] }
        if ($LASTEXITCODE -or !$container) { throw 'MySQL failed to start. See ps04-mysql-start-error.log.' }
        $env:PS04_MYSQL_CONTAINER = $container
        for ($attempt = 0; $attempt -lt 120; $attempt++) {
            docker exec $container mysql '--protocol=TCP' '--host=127.0.0.1' '--user=ps04' '--password=ps04-local' '--database=ps04' '--execute=SELECT 1' `
                *> "$logs/ps04-mysql-readiness.log"
            if ($LASTEXITCODE -eq 0) { break }
            Start-Sleep -Seconds 1
        }
        if ($LASTEXITCODE) { throw 'MySQL TCP readiness timed out.' }
    }

    if ($container) {
        $redis = docker run -d --rm --name "dd-ps04-redis-$PID" -p "127.0.0.1::6379" redis:7-alpine
        if ($LASTEXITCODE -or $redis -notmatch '^[0-9a-f]{64}$') { throw 'Redis failed to start.' }
        $binding = docker port $redis 6379/tcp
        if ($LASTEXITCODE -or $binding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Isolated Redis port unavailable.' }
        $env:REDIS_HOST_PORT = $Matches[1]
    }
    $spring = Start-Process -FilePath $java.Source -ArgumentList @(
        '-jar', ('"{0}"' -f $jar), '--spring.profiles.active=local,identity-demo,recipient-demo',
        ('"--delivery.recipient.demo-inbox={0}/delivery/target/demo-recipient-inbox"' -f $root)
    ) -WorkingDirectory "$root/delivery" -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$logs/ps04-spring.log" -RedirectStandardError "$logs/ps04-spring-error.log"
    Wait-Http "http://127.0.0.1:$ApiPort/api/v1/system/health" $spring
    $vite = Start-Process -FilePath $node.Source -ArgumentList @(
        'node_modules/vite/bin/vite.js', '--port', "$WebPort", '--strictPort'
    ) -WorkingDirectory "$root/web" -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$logs/ps04-vite.log" -RedirectStandardError "$logs/ps04-vite-error.log"
    Wait-Http "$env:PS04_ORIGIN/api/v1/system/health" $vite

    & $node.Source web/tests/pickup-station.e2e.mjs *> "$logs/ps04-browser-e2e.log"
    if ($LASTEXITCODE) { throw "Browser validation exited with $LASTEXITCODE. See $logs/ps04-browser-e2e.log." }
} finally {
    if ($vite -and !$vite.HasExited) { Stop-Process -Id $vite.Id -ErrorAction SilentlyContinue }
    if ($spring -and !$spring.HasExited) { Stop-Process -Id $spring.Id -ErrorAction SilentlyContinue }
    if ($native -and !$native.HasExited) {
        & "$base/bin/mysqladmin.exe" --host=127.0.0.1 "--port=$MysqlPort" --user=root shutdown `
            *> "$logs/ps04-native-mysql-stop.log"
        if (!$native.WaitForExit(10000)) { Stop-Process -Id $native.Id -ErrorAction SilentlyContinue }
    }
    if ($redis -match '^[0-9a-f]{64}$') { docker stop $redis *> "$logs/ps04-redis-stop.log" }
    if ($container) {
        docker logs $container *> "$logs/ps04-mysql.log"
        docker stop $container *> "$logs/ps04-mysql-stop.log"
    }
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
    }
    Pop-Location
}
