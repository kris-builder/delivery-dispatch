# Loaded by demo.ps1 only for -Action Smoke.

function Get-SmokeImageTags {
    foreach ($service in 'backend', 'ai', 'web') {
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
    foreach ($service in 'mysql', 'redis', 'backend', 'ai', 'web') {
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

    $script:smokePhase = '构建镜像并等待五服务'
    Write-Host "启动 $ProjectName，nginx 端口 $($Config.Port)。"
    $build = @(docker compose @compose up -d --build --wait --wait-timeout 240 2>&1 | ForEach-Object { "$_" })
    if ($LASTEXITCODE -ne 0) {
        Write-SmokeLogSummary 'Compose 构建与启动' $build
        throw 'Compose 启动失败。'
    }
    $containers = @(Get-DemoContainers)
    Assert-DemoTarget $Config $containers
    foreach ($service in 'mysql', 'redis', 'backend', 'ai', 'web') {
        $container = $containers | Where-Object { $_.Config.Labels.'com.docker.compose.service' -eq $service }
        if ($container.State.Health.Status -ne 'healthy') { throw "服务 $service 未就绪。" }
        Write-Host "$service healthy"
    }

    $script:smokePhase = '空库迁移与规则模式'
    $count = 'SELECT COUNT(*) FROM parcel;' | docker compose @compose exec -T mysql sh -c 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --batch --skip-column-names --user="$MYSQL_USER" "$MYSQL_DATABASE"' 2>$null
    if ($LASTEXITCODE -ne 0 -or $count -cne '0') { throw '迁移后的运单表应为空。' }
    $mode = docker compose @compose exec -T ai python -c 'import json, urllib.request; print(json.load(urllib.request.urlopen("http://127.0.0.1:18081/health", timeout=5))["mode"])' 2>$null
    if ($LASTEXITCODE -ne 0 -or $mode -cne 'deterministic') { throw '客服应使用规则模式。' }
    Write-Host '空库迁移完成，运单表 0 行，客服为 deterministic。'

    $script:smokePhase = '经 nginx 登录员工并装载 8 票'
    Invoke-ShowcaseSeed $Config 2>$null

    $script:smokePhase = '经 nginx 走收件人 OTP 并查件'
    $phone = '+8610000000101'
    $challenge = Invoke-SmokeRequest '/recipient-auth/otp-challenges' @{ phone = $phone } 202
    $otp = Invoke-SmokeRequest '/recipient-auth/demo-inbox' @{ challengeId = $challenge.challengeId }
    $recipient = Invoke-SmokeRequest '/recipient-auth/login' @{ phone = $phone; challengeId = $challenge.challengeId; code = $otp.code }
    if ($recipient.type -cne 'RECIPIENT') { throw '未建立收件人会话。' }
    $page = Invoke-SmokeRequest '/me/parcels'
    $parcel = $page.items | Where-Object waybillNo -CEQ '000726080001'
    if ($parcel.parcelId -cnotmatch '^[0-9]+$') { throw '未查到已造数的收件人运单。' }
    $path = "/me/parcels/$($parcel.parcelId)"
    $detail = Invoke-SmokeRequest $path
    if ($detail.waybillNo -cne '000726080001' -or $detail.actualDelivery.kind -cne 'DELIVERED_TO_RECIPIENT' -or
        $detail.actualDelivery.signType -cne 'SELF' -or !$detail.actualDelivery.deliveredAt) {
        throw '查件缺少真实交接记录。'
    }

    $script:smokePhase = '经 nginx 验证客服问答'
    $reply = Invoke-SmokeRequest "$path/support-messages" @{ question = '这票实际是什么时候、怎么交接的？' }
    if ($reply.degraded -ne $false -or $reply.facts.parcelId -cne $parcel.parcelId -or
        $reply.facts.holderKind -cne 'RECIPIENT' -or
        $reply.facts.actualDelivery.kind -cne $detail.actualDelivery.kind -or
        $reply.facts.actualDelivery.deliveredAt -ne $detail.actualDelivery.deliveredAt -or
        $reply.facts.actualDelivery.signType -cne $detail.actualDelivery.signType -or
        $reply.answer -notmatch '实际交接时间为北京时间.+交接方式为本人签收') {
        throw '客服未返回与查件一致的本人签收记录。'
    }
    Write-Host '冒烟通过。运单 000726080001 已由本人签收，规则问答返回实际北京时间，degraded=false。'
}
