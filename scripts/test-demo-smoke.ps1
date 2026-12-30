# Loaded by demo.ps1 only for -Action Smoke.

function Get-SmokeImageTags {
    foreach ($service in 'backend', 'web') {
        $tag = "${ProjectName}-${service}:latest"
        $match = @(docker image ls -q --filter "reference=$tag" 2>$null)
        if ($LASTEXITCODE -ne 0) { throw '无法列出演示镜像。' }
        if ($match.Count) { $tag }
    }
}

function Assert-SmokeProjectEmpty($Containers) {
    $networks = @(docker network ls -q --filter "label=com.docker.compose.project=$ProjectName" 2>$null)
    if ($LASTEXITCODE -ne 0) { throw '无法列出演示网络。' }
    $volumes = @(docker volume ls -q --filter "label=com.docker.compose.project=$ProjectName" 2>$null)
    if ($LASTEXITCODE -ne 0) { throw '无法列出演示卷。' }
    $images = @(Get-SmokeImageTags)
    if ($Containers.Count -or $networks.Count -or $volumes.Count -or $images.Count) {
        Write-Host "项目 $ProjectName 已有资源，请为冒烟选择新项目名。"
        throw '冒烟项目必须为空。'
    }
}

function Write-SmokeLogSummary([string]$Source, $Lines) {
    # Emit only fixed categories and counts. Never upload arbitrary logs, request data or Compose config.
    $signals = [ordered]@{
        '端口被占用' = 'port is already allocated|address already in use|ports are not available'
        '拉取或构建失败' = 'failed to solve|failed to resolve|failed to fetch|pull access denied|failed to authorize|npm error|BUILD FAILURE'
        '服务未就绪' = 'is unhealthy|dependency failed to start|waiting for.*timed out'
        '数据库或迁移异常' = 'Flyway.*(?:Exception|failed)|Migration.*failed|Access denied for user|Communications link failure'
        '应用启动异常' = 'APPLICATION FAILED TO START|Application run failed|Application startup failed|upstream timed out|connect\(\) failed'
        '错误级别日志' = '\bERROR\b|\[error\]|\[emerg\]|Traceback \(most recent call last\)'
    }
    Write-Host "$Source 日志（采集 $($Lines.Count) 行，按类别计数）"
    foreach ($signal in $signals.GetEnumerator()) {
        $count = @($Lines -match $signal.Value).Count
        if ($count) { Write-Host "  $($signal.Key) $count" }
    }
}

function Write-SmokeDiagnostics($Config) {
    $compose = $Config.Compose
    foreach ($service in 'mysql', 'redis', 'backend', 'web') {
        $id = docker compose @compose ps -a -q $service 2>$null
        if ($LASTEXITCODE -ne 0 -or !$id) {
            Write-Host "$service 未取得容器状态"
            continue
        }
        $state = docker inspect --format '{{.State.Status}} exit={{.State.ExitCode}} health={{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' $id 2>$null
        if ($LASTEXITCODE -eq 0) { Write-Host "$service $state" }
        $logs = @(docker compose @compose logs --no-color --tail 100 $service 2>&1 | ForEach-Object { "$_" })
        Write-SmokeLogSummary $service $logs
    }
}

function Remove-SmokeProject($Config) {
    $null = @(Get-DemoContainers)
    Assert-DemoVolume $Config
    $compose = $Config.Compose
    $cleanup = @(docker compose @compose down --volumes --timeout 10 2>&1 | ForEach-Object { "$_" })
    if ($LASTEXITCODE -ne 0) {
        Write-SmokeLogSummary '清理' $cleanup
        throw "项目 $ProjectName 清理失败。"
    }
    $tags = @(Get-SmokeImageTags)
    if ($tags.Count) {
        $cleanup = @(docker image rm @tags 2>&1 | ForEach-Object { "$_" })
        if ($LASTEXITCODE -ne 0) {
            Write-SmokeLogSummary '镜像标签清理' $cleanup
            throw "项目 $ProjectName 的镜像标签清理失败。"
        }
    }
    Assert-SmokeProjectEmpty @(Get-DemoContainers)
    Write-Host "已清理隔离项目 $ProjectName 的容器、网络、卷及镜像标签。"
}

function Invoke-DemoSmoke($Config) {
    $compose = $Config.Compose
    $api = "http://127.0.0.1:$($Config.Port)/api/v1"
    $session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()

    function Invoke-SmokeRequest([string]$Path, $Body, [int]$ExpectedStatus = 200) {
        $request = @{
            Uri = "$api$Path"
            WebSession = $session
            NoProxy = $true
            TimeoutSec = 15
            SkipHttpErrorCheck = $true
            StatusCodeVariable = 'status'
        }
        if ($null -ne $Body) {
            $csrf = Invoke-SmokeRequest '/auth/csrf'
            $request.Method = 'Post'
            $request.Headers = @{ $csrf.headerName = $csrf.token }
            $request.ContentType = 'application/json; charset=utf-8'
            $request.Body = ConvertTo-Json -InputObject $Body -Compress
        }
        $response = Invoke-RestMethod @request
        Write-Host "$Path HTTP $status"
        if ($status -ne $ExpectedStatus) { throw 'HTTP 状态不符。' }
        $response
    }

    $script:smokePhase = '构建镜像并等待四服务'
    Write-Host "启动 $ProjectName，nginx 端口 $($Config.Port)。"
    $build = @(docker compose @compose up -d --build --wait --wait-timeout 240 2>&1 | ForEach-Object { "$_" })
    if ($LASTEXITCODE -ne 0) {
        Write-SmokeLogSummary 'Compose 构建与启动' $build
        throw 'Compose 启动失败。'
    }
    $containers = @(Get-DemoContainers)
    Assert-DemoTarget $Config $containers
    foreach ($service in 'mysql', 'redis', 'backend', 'web') {
        $container = $containers | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq $service }
        if ($container.State.Health.Status -ne 'healthy') { throw "服务 $service 未就绪。" }
        Write-Host "$service healthy"
    }

    $script:smokePhase = '空库迁移'
    $count = 'SELECT COUNT(*) FROM parcel;' | docker compose @compose exec -T mysql sh -c 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --batch --skip-column-names --user="$MYSQL_USER" "$MYSQL_DATABASE"' 2>$null
    if ($LASTEXITCODE -ne 0 -or $count -cne '0') { throw '迁移后的运单表应为空。' }
    Write-Host '空库迁移完成，运单表 0 行。'

    $script:smokePhase = '经 nginx 登录员工并装载 8 票'
    Invoke-ShowcaseSeed $Config 2>$null

    $script:smokePhase = '经 nginx 验证员工查件和已退役入口'
    $index = Invoke-WebRequest "http://127.0.0.1:$($Config.Port)/" -NoProxy
    if ($index.StatusCode -ne 200) { throw '员工入口未加载。' }
    $oldPage = Invoke-WebRequest "http://127.0.0.1:$($Config.Port)/recipient.html" -NoProxy -SkipHttpErrorCheck
    if ($oldPage.StatusCode -ne 404) { throw '旧收件人页面仍可达。' }
    $null = Invoke-SmokeRequest '/me/parcels' $null 401
    $null = Invoke-SmokeRequest '/recipient-auth/otp-challenges' @{ phone = '+8610000000101' } 401
    $employee = Invoke-SmokeRequest '/employee-auth/login' @{ loginName = 'dispatcher-zhou'; password = $Config.Password }
    if ($employee.type -cne 'EMPLOYEE') { throw '未建立员工会话。' }
    $null = Invoke-SmokeRequest '/me/parcels/1/proof' $null 403
    $parcel = Invoke-SmokeRequest '/staff/parcels?waybillNo=000726080001'
    if ($parcel.parcelId -cnotmatch '^[0-9]+$') { throw '未查到已造数的员工运单。' }
    $detail = Invoke-SmokeRequest "/staff/parcels/$($parcel.parcelId)/delivery-outcome"
    if ($detail.actualDelivery.kind -cne 'DELIVERED_TO_RECIPIENT' -or
        $detail.actualDelivery.signType -cne 'SELF' -or !$detail.actualDelivery.deliveredAt) {
        throw '查件缺少真实交接记录。'
    }
    Write-Host '冒烟通过。员工可追溯本人签收的运单 000726080001；旧页面与旧公开接口已关闭。'
}
