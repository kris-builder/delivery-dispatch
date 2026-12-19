[CmdletBinding()]
param(
    [ValidateSet('Up', 'Check', 'Reset', 'Smoke')] [string]$Action = 'Up',
    [ValidatePattern('^delivery-interview-[a-z0-9-]{1,32}$')] [string]$ProjectName = 'delivery-interview-a',
    [string]$EnvFile = '.env.demo',
    [ValidateRange(1, 65535)] [int]$WebPort,
    [switch]$SetupOnly
)

$ErrorActionPreference = 'Stop'
$smoke = $Action -eq 'Smoke'
if ($smoke -and !$PSBoundParameters.ContainsKey('ProjectName')) {
    $ProjectName = "delivery-interview-smoke-$([Guid]::NewGuid().ToString('N').Substring(0, 12))"
}
if ($smoke -and !$PSBoundParameters.ContainsKey('EnvFile')) { $EnvFile = ".env.demo-$ProjectName" }
$root = Split-Path -Parent $PSScriptRoot
$composeFile = Join-Path $root 'compose.demo.yaml'
$envPath = [IO.Path]::GetFullPath($EnvFile, $root)
if ([IO.Path]::GetDirectoryName($envPath) -ne $root -or [IO.Path]::GetFileName($envPath) -notmatch '^\.env\.demo(?:-[a-z0-9-]+)?$') {
    throw '请在此工作树根目录使用 .env.demo 或 .env.demo-<名称>。'
}
if ($SetupOnly -and $smoke) { throw 'Smoke 需要验证历史场景，请去掉 -SetupOnly。' }
. (Join-Path $PSScriptRoot 'seed-showcase-demo.ps1')
if ($smoke) {
    $PSNativeCommandUseErrorActionPreference = $false
    . (Join-Path $PSScriptRoot 'test-demo-smoke.ps1')
}

function New-DemoSecret {
    [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).ToLowerInvariant()
}

function New-DemoConfig([string]$Path, [string]$Instance, [int]$Port, [switch]$Offline) {
    $llmEnabled = if ($Offline) { '0' } else { '1' }
    $configuration = @"
DEMO_INSTANCE=$Instance
MYSQL_DATABASE=delivery_demo_$Instance
MYSQL_USER=delivery_app
MYSQL_PASSWORD=$(New-DemoSecret)
MYSQL_ROOT_PASSWORD=$(New-DemoSecret)
INTERNAL_SERVICE_TOKEN=$(New-DemoSecret)
AI_SUPPORT_SCOPE_SECRET=$(New-DemoSecret)
DELIVERY_DEMO_TEMPORARY_PASSWORD=$(New-DemoSecret)
DELIVERY_API_DOCS_ENABLED=true
WEB_HOST_PORT=$Port
LLM_ENABLED=$llmEnabled
LLM_API_KEY=
LLM_MODEL=
LLM_PROXY=
"@
    $options = [IO.FileStreamOptions]::new()
    $options.Mode = [IO.FileMode]::CreateNew
    $options.Access = [IO.FileAccess]::Write
    if (!$IsWindows) { $options.UnixCreateMode = [IO.UnixFileMode]'UserRead, UserWrite' }
    $file = [IO.File]::Open($Path, $options)
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($configuration + [Environment]::NewLine)
        $file.Write($bytes, 0, $bytes.Length)
    } finally {
        $file.Dispose()
    }
    Write-Host "合成演示配置 $Path"
}

function Read-DemoConfig([string]$Path) {
    $compose = @('--project-directory', $root, '-p', $projectName, '-f', $composeFile, '--env-file', $Path)
    # Keep resolved credentials in memory. Suppress Compose diagnostics that could include file contents.
    $json = docker compose @compose config --format json 2>$null
    if ($LASTEXITCODE -ne 0) { throw "Compose 配置无效，请检查 $Path。" }
    $config = ($json -join "`n") | ConvertFrom-Json
    $mysql = $config.services.mysql.environment
    $backend = $config.services.backend.environment
    $ai = $config.services.ai.environment
    $volume = $config.volumes.'mysql-demo-data'
    $instance = $volume.labels.'delivery.demo.instance'
    $port = $config.services.web.ports[0]
    if ($config.name -ne $projectName -or $instance -cnotmatch '^[a-f0-9]{12}$' -or
        $volume.name -cne "${projectName}_mysql-demo-$instance" -or
        $mysql.MYSQL_DATABASE -cne "delivery_demo_$instance" -or $backend.MYSQL_DATABASE -cne $mysql.MYSQL_DATABASE -or
        $port.host_ip -ne '127.0.0.1' -or $port.target -ne 80) {
        throw "拒绝未知项目、卷、数据库或外网绑定。请检查 $Path 和当前终端的 Compose 变量。"
    }
    if ($mysql.MYSQL_USER -cnotmatch '^[a-zA-Z][a-zA-Z0-9_]{0,31}$' -or $mysql.MYSQL_USER -eq 'root') {
        throw 'MYSQL_USER 必须是独立的演示应用账号。'
    }
    $secrets = @($mysql.MYSQL_PASSWORD, $mysql.MYSQL_ROOT_PASSWORD, $backend.INTERNAL_SERVICE_TOKEN, $backend.AI_SUPPORT_SCOPE_SECRET)
    foreach ($secret in $secrets) {
        if ($secret -notmatch '^\S{32,}$' -or $secret -match '^(replace-with-|local-ai-)') {
            throw 'MySQL 和 AI 需要各自的随机凭据。请检查演示配置及当前终端变量。'
        }
    }
    if (@($secrets | Sort-Object -CaseSensitive -Unique).Count -ne $secrets.Count -or
        $backend.DELIVERY_DEMO_TEMPORARY_PASSWORD -notmatch '^\S{12,72}$' -or
        [Text.Encoding]::UTF8.GetByteCount($backend.DELIVERY_DEMO_TEMPORARY_PASSWORD) -gt 72 -or
        $backend.DELIVERY_DEMO_TEMPORARY_PASSWORD -match '^(replace-with-|local-ai-)' -or
        $secrets -ccontains $backend.DELIVERY_DEMO_TEMPORARY_PASSWORD) {
        throw '演示员工密码必须独立设置，MySQL 和 AI 的随机凭据也必须各不相同。'
    }
    if ([bool]$ai.LLM_API_KEY.Trim() -ne [bool]$ai.LLM_MODEL.Trim()) {
        throw 'LLM_API_KEY 和 LLM_MODEL 必须同时配置或同时留空。'
    }
    return @{
        Compose = $compose
        Path = $Path
        Instance = $instance
        Volume = $volume.name
        Database = $mysql.MYSQL_DATABASE
        Port = [int]$port.published
        Password = $backend.DELIVERY_DEMO_TEMPORARY_PASSWORD
    }
}

function Get-DemoContainers {
    $ids = @(docker ps -aq --filter "label=com.docker.compose.project=$projectName" 2>$null)
    if ($LASTEXITCODE -ne 0) { throw 'Docker 无法列出当前演示容器。' }
    $pathComparison = if ($IsWindows) { [StringComparison]::OrdinalIgnoreCase } else { [StringComparison]::Ordinal }
    foreach ($id in $ids) {
        $inspection = docker inspect $id 2>$null | ConvertFrom-Json
        if ($LASTEXITCODE -ne 0) { throw "无法检查演示容器 $id。" }
        $labels = $inspection.Config.Labels
        if (![string]::Equals($labels.'com.docker.compose.project.working_dir', $root, $pathComparison) -or
            ![string]::Equals($labels.'com.docker.compose.project.config_files', $composeFile, $pathComparison)) {
            throw "项目 $projectName 已被另一工作树或 Compose 文件占用。"
        }
        $inspection
    }
}

function Assert-DemoVolume($Config) {
    $label = docker volume inspect --format '{{index .Labels "delivery.demo.instance"}} {{index .Labels "com.docker.compose.project"}}' $Config.Volume 2>$null
    if ($LASTEXITCODE -eq 0 -and $label -cne "$($Config.Instance) $projectName") {
        throw "拒绝使用标识不符的卷 $($Config.Volume)。"
    }
}

function Assert-DemoTarget($Config, $Containers) {
    $mysql = $Containers | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq 'mysql' }
    $mount = $mysql.Mounts | Where-Object Destination -eq '/var/lib/mysql'
    if ($mount.Name -cne $Config.Volume -or $mysql.Config.Env -cnotcontains "MYSQL_DATABASE=$($Config.Database)") {
        throw "当前容器与 $($Config.Path) 选择的 MySQL 不一致。"
    }
    $web = $Containers | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq 'web' }
    $bound = $web.HostConfig.PortBindings.'80/tcp'
    if ($bound.HostIp -ne '127.0.0.1' -or $bound.HostPort -ne "$($Config.Port)") {
        throw "当前 Web 端口与 $($Config.Path) 配置不一致。"
    }
}

function Start-Demo($Config) {
    $compose = $Config.Compose
    docker compose @compose up -d --build --wait --wait-timeout 240
    if ($LASTEXITCODE -ne 0) {
        docker compose @compose ps -a
        throw '镜像构建或服务就绪检查失败。使用相同 --env-file 运行 docker compose ps -a 和 logs <服务名>。'
    }
    Assert-DemoTarget $Config @(Get-DemoContainers)
    docker compose @compose ps
    if ($LASTEXITCODE -ne 0) { throw '无法读取 Compose 服务健康状态。' }
}

# Smoke owns its resources for the lifetime of this invocation.
$smokeConfig = $null
$smokeEnvCreated = $false
$smokePhase = '隔离检查'
# Serialize setup and seed in this worktree. The open handle is released even on failure.
$lock = [IO.File]::Open((Join-Path $root '.env.demo.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$overrides = @{}
try {
    # Compose gives process variables priority over --env-file. Keep this stack on its own file.
    $overrideNames = @('DEMO_INSTANCE', 'MYSQL_DATABASE', 'MYSQL_USER', 'MYSQL_PASSWORD', 'MYSQL_ROOT_PASSWORD',
            'INTERNAL_SERVICE_TOKEN', 'AI_SUPPORT_SCOPE_SECRET', 'DELIVERY_DEMO_TEMPORARY_PASSWORD',
            'DELIVERY_API_DOCS_ENABLED', 'WEB_HOST_PORT', 'LLM_ENABLED', 'LLM_BASE_URL', 'LLM_API_KEY', 'LLM_MODEL', 'LLM_PROXY', 'NPM_REGISTRY')
    if ($smoke) { $overrideNames += @(Get-ChildItem Env:COMPOSE_* | ForEach-Object Name) }
    foreach ($name in $overrideNames) {
        $overrides[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue
    }
    $running = @(Get-DemoContainers)
    if ($smoke) {
        Assert-SmokeProjectEmpty $running
        $smokePhase = '生成临时配置'
        if (Test-Path -LiteralPath $envPath) {
            Write-Host '临时配置路径已被占用，请选择新的 -EnvFile。'
            throw '冒烟需要新配置。'
        }
        $port = if ($WebPort) { $WebPort } else { 5533 }
        $id = (New-DemoSecret).Substring(0, 12)
        New-DemoConfig $envPath $id $port -Offline
        $smokeEnvCreated = $true
        $config = Read-DemoConfig $envPath
        Assert-DemoVolume $config
        $smokeConfig = $config
        Invoke-DemoSmoke $config
        return
    }
    if (!(Test-Path -LiteralPath $envPath)) {
        if ($Action -ne 'Up' -or $running.Count -gt 0) {
            throw '缺少已有演示的配置文件，请用 -EnvFile 指定当前项目使用的文件。'
        }
        $id = (New-DemoSecret).Substring(0, 12)
        $port = if ($WebPort) { $WebPort } else { 5517 }
        New-DemoConfig $envPath $id $port
    }
    $config = Read-DemoConfig $envPath
    Assert-DemoVolume $config
    Write-Host "演示目标 $projectName / $($config.Database) / 127.0.0.1:$($config.Port)"
    if ($WebPort -and $WebPort -ne $config.Port -and $Action -ne 'Reset') {
        throw "已存在 $envPath。要换端口，请更新其 WEB_HOST_PORT 后运行 Up。"
    }
    if ($Action -eq 'Check') {
        Assert-DemoTarget $config $running
        $compose = $config.Compose
        docker compose @compose ps -a
        if ($LASTEXITCODE -ne 0) { throw '无法读取 Compose 服务健康状态。' }
        foreach ($service in @('mysql','redis','backend','ai','web')) {
            $container = $running | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq $service }
            if ($container.State.Health.Status -ne 'healthy') { throw "服务 $service 未就绪。" }
        }
        if (!$SetupOnly) { Invoke-ShowcaseSeed $config -CheckOnly }
    } elseif ($Action -eq 'Reset') {
        Assert-DemoTarget $config $running
        $id = (New-DemoSecret).Substring(0, 12)
        $port = if ($WebPort) { $WebPort } else { $config.Port }
        $newPath = Join-Path $root ".env.demo-$id"
        Write-Host "创建新场景 $projectName / delivery_demo_$id / 127.0.0.1:$port。原卷 $($config.Volume) 保留。"
        New-DemoConfig $newPath $id $port
        $newConfig = Read-DemoConfig $newPath
        if ($newConfig.Instance -cne $id) { throw '终端中的 DEMO_INSTANCE 覆盖了新场景，已停止切换。' }
        Assert-DemoVolume $newConfig
        Write-Host "后续使用 -EnvFile .env.demo-$id 检查或运行新场景。"
        Start-Demo $newConfig
        if (!$SetupOnly) { Invoke-ShowcaseSeed $newConfig }
    } else {
        if ($running.Count -gt 0) {
            # Up may rebind Web, but changing the data volume requires an explicit Reset.
            $mysql = $running | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq 'mysql' }
            if ($mysql -and ($mysql.Mounts | Where-Object Destination -eq '/var/lib/mysql').Name -cne $config.Volume) {
                throw '当前 MySQL 卷与选中场景不同。请先核对配置，用 Reset 创建新场景，或停止当前演示容器后再切换。'
            }
        }
        Start-Demo $config
        if (!$SetupOnly) { Invoke-ShowcaseSeed $config }
    }
    if ($Action -ne 'Reset') { Write-Host "演示入口 http://127.0.0.1:$($config.Port)" }
} catch {
    if (!$smoke) { throw }
    if ($smokeConfig) { Write-SmokeDiagnostics $smokeConfig }
    throw "Compose 冒烟失败（$smokePhase）。"
} finally {
    try {
        if ($smokeConfig) { Remove-SmokeProject $smokeConfig }
    } finally {
        try {
            if ($smokeEnvCreated) { [IO.File]::Delete($envPath) }
        } finally {
            foreach ($name in $overrides.Keys) {
                if ($null -ne $overrides[$name]) {
                    [Environment]::SetEnvironmentVariable($name, $overrides[$name], 'Process')
                }
            }
            $lock.Dispose()
        }
    }
}
