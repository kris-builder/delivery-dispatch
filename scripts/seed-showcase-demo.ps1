param(
    [ValidateRange(1, 65535)] [int]$ApiPort = 8080,
    [string]$DemoPassword = $(if ($env:DELIVERY_DEMO_TEMPORARY_PASSWORD) { $env:DELIVERY_DEMO_TEMPORARY_PASSWORD } else { 'Demo1234!' }),
    [string]$MysqlDatabase = $(if ($env:MYSQL_DATABASE) { $env:MYSQL_DATABASE } else { 'delivery_local' })
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$api = "http://127.0.0.1:$ApiPort/api/v1"
$batchNo = 'SHOWCASE-JA-2026-01'

function Invoke-Api {
    param(
        $Session,
        [string]$Method,
        [string]$Path,
        $Body = $null,
        [string]$IdempotencyKey = ''
    )
    $headers = @{}
    if ($Method -ne 'Get') {
        $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $Session
        $headers[$csrf.headerName] = $csrf.token
    }
    if ($IdempotencyKey) {
        $headers['Idempotency-Key'] = $IdempotencyKey
    }
    $params = @{
        Uri        = "$api$Path"
        Method     = $Method
        WebSession = $Session
        Headers    = $headers
    }
    if ($null -ne $Body) {
        $params['ContentType'] = 'application/json; charset=utf-8'
        $params['Body'] = [Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10))
    } elseif ($Method -ne 'Get') {
        # 无 body 的写请求也必须带 JSON Content-Type：Spring Security 的 MVC 匹配器
        # 对无 Content-Type 的 @RequestBody 端点会落入 denyAll（403 FORBIDDEN）。
        $params['ContentType'] = 'application/json; charset=utf-8'
        $params['Body'] = [Text.Encoding]::UTF8.GetBytes('{}')
    }
    Invoke-RestMethod @params
}

function Login-Employee([string]$loginName, [string]$password) {
    $session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $res = Invoke-Api -Session $session -Method Post -Path '/employee-auth/login' -Body @{
        loginName = $loginName
        password  = $password
    }
    if ($res.mustChangePassword) {
        throw "账号 $loginName 仍需修改临时密码，请确认后端以 --spring.profiles.active=local,identity-demo,recipient-demo,demo-showcase 启动。"
    }
    return $session
}

function To-Utf8HexLiteral([string]$Value) {
    $bytes = [Text.Encoding]::UTF8.GetBytes($Value)
    $hex = [BitConverter]::ToString($bytes).Replace('-', '')
    return "CONVERT(X'$hex' USING utf8mb4)"
}

Write-Host "[1/7] 登录江岸演示账号..." -ForegroundColor Cyan
$dispatcher = Login-Employee 'dispatcher-zhou' $DemoPassword
$operator   = Login-Employee 'operator-xu' $DemoPassword
$courier    = Login-Employee 'courier-chen' $DemoPassword

# 检查是否已完成演示数据演进（以 000726080001 已签收为准）
try {
    $check = Invoke-Api -Session $dispatcher -Method Get -Path '/staff/parcels?waybillNo=000726080001'
    if ($check.events | Where-Object { $_.type -eq 'DELIVERED_TO_RECIPIENT' }) {
        Write-Host "演示批次 $batchNo 已完成装载，跳过重复造数。" -ForegroundColor Yellow
        exit 0
    }
} catch {
    # 尚未装载，继续执行
}

Write-Host "[2/7] 配置片区路由规则..." -ForegroundColor Cyan
$areas = (Invoke-Api -Session $dispatcher -Method Get -Path '/staff/areas').items
$eastArea = $areas | Where-Object code -eq 'EAST' | Select-Object -First 1
$westArea = $areas | Where-Object code -eq 'WEST' | Select-Object -First 1
if (!$eastArea -or !$westArea) { throw '未找到江岸东/西片区。' }

$existingRules = (Invoke-Api -Session $dispatcher -Method Get -Path '/staff/area-rules?pageSize=100').items
$desiredRules = @(
    @{ street = '解放大道'; community = '万科城';     areaId = $eastArea.id }
    @{ street = '中山大道'; community = '天地御江苑'; areaId = $eastArea.id }
    @{ street = '黄浦大街'; community = '百步亭花园'; areaId = $westArea.id }
)
foreach ($r in $desiredRules) {
    try {
        $null = Invoke-Api -Session $dispatcher -Method Post -Path '/staff/area-rules' -Body $r
    } catch {
        if ($_.Exception.Response.StatusCode.value__ -ne 409) { throw }
    }
}

Write-Host "[3/7] 导入真实感演示入站清单（8 票）..." -ForegroundColor Cyan
$parcels = @(
    @{ waybillNo = '000726080001'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     address = '张先生 · 武汉市江岸区解放大道1288号 万科城3栋902室';     target = '已签收' }
    @{ waybillNo = '000726080002'; recipientPhone = '+8610000000101'; street = '中山大道'; community = '天地御江苑'; address = '张先生 · 武汉市江岸区中山大道1515号 天地御江苑2栋1601室'; target = '已领在途' }
    @{ waybillNo = '000726080003'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     address = '张先生 · 武汉市江岸区解放大道1288号 万科城5栋403室';     target = '失败待返站' }
    @{ waybillNo = '000726080004'; recipientPhone = '+8610000000102'; street = '中山大道'; community = '天地御江苑'; address = '李女士 · 武汉市江岸区中山大道1515号 天地御江苑6栋1104室'; target = '失败待返站' }
    @{ waybillNo = '000726080005'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     address = '张先生 · 武汉市江岸区解放大道1288号 万科城1栋2201室';   target = '已发布待领' }
    @{ waybillNo = '000726080006'; recipientPhone = '+8610000000102'; street = '中山大道'; community = '天地御江苑'; address = '李女士 · 武汉市江岸区中山大道1515号 天地御江苑1栋802室';  target = '已发布待领' }
    @{ waybillNo = '000726080007'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     address = '张先生 · 武汉市江岸区解放大道1288号 万科城8栋501室';     target = '待派草案' }
    @{ waybillNo = '000726080008'; recipientPhone = '+8610000000102'; street = '黄浦大街'; community = '百步亭花园'; address = '李女士 · 武汉市江岸区黄浦大街266号 百步亭花园温馨苑4栋301室'; target = '待派草案' }
)

$batch = Invoke-Api -Session $dispatcher -Method Post -Path '/staff/inbound-batches' -Body @{
    targetNetworkCode = 'JIANGAN-DEMO'
    sourceBatchNo     = $batchNo
    parcels           = $parcels | ForEach-Object {
        @{
            waybillNo      = $_.waybillNo
            recipientPhone = $_.recipientPhone
            street         = $_.street
            community      = $_.community
            address        = $_.address
        }
    }
}

Write-Host "[4/7] 操作员扫码实收全批次 8 票..." -ForegroundColor Cyan
foreach ($p in $parcels) {
    $null = Invoke-Api -Session $operator -Method Post -Path "/staff/inbound-batches/$($batch.id)/receipts" `
        -Body @{ waybillNo = $p.waybillNo } -IdempotencyKey "showcase-in-$($p.waybillNo)"
}

Write-Host "[5/7] 写入演示上门履约约定..." -ForegroundColor Cyan
$beijingNow = [TimeZoneInfo]::ConvertTimeBySystemTimeZoneId([DateTimeOffset]::UtcNow, 'China Standard Time')
$nowSql = $beijingNow.ToString('yyyy-MM-dd HH:mm:ss')
$caseLines = ($parcels | ForEach-Object {
    "WHEN '$($_.waybillNo)' THEN $(To-Utf8HexLiteral $_.address)"
}) -join "`n"
$waybillList = ($parcels | ForEach-Object { "'$($_.waybillNo)'" }) -join ', '
$consentRef = To-Utf8HexLiteral '演示上门配送确认'

$agreementSql = @"
INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at, consent_reference)
SELECT p.id, 'HOME',
       CASE p.waybill_no
$caseLines
       END,
       'SYNTHETIC', '$nowSql', $consentRef
FROM org_unit u
JOIN parcel p ON p.network_id = u.id
WHERE u.code = 'JIANGAN-DEMO'
  AND p.waybill_no IN ($waybillList)
  AND NOT EXISTS (SELECT 1 FROM delivery_agreement a WHERE a.parcel_id = p.id);
"@

$agreementSql | docker compose --project-directory $project exec -T mysql sh -c "export MYSQL_PWD=`"`$MYSQL_PASSWORD`"; exec mysql --default-character-set=utf8mb4 --user=`"`$MYSQL_USER`" `"$MysqlDatabase`""
if ($LASTEXITCODE -ne 0) {
    throw '写入演示上门约定失败，请检查 MySQL 容器与 MYSQL_DATABASE。'
}

Write-Host "[6/7] 调度员生成配送草案并发布前 6 票（保留 2 票为待派草案）..." -ForegroundColor Cyan
$atIso = $beijingNow.ToString('yyyy-MM-ddTHH:mm:ss+08:00')
$shifts = (Invoke-Api -Session $dispatcher -Method Get -Path "/staff/delivery-plans/eligible-shifts?at=$([Uri]::EscapeDataString($atIso))").items
$shift = $shifts | Select-Object -First 1
if (!$shift) { throw "未查到当前北京时间 ($atIso) 有效班次。" }

$draft = Invoke-Api -Session $dispatcher -Method Post -Path '/staff/delivery-plans' -Body @{
    batchId = $batch.id
    shiftId = $shift.shiftId
    at      = $atIso
}

$allDraftItems = @($draft.groups | ForEach-Object { $_.items })
$toReleaseWaybills = @('000726080001', '000726080002', '000726080003', '000726080004', '000726080005', '000726080006')
$releaseItems = $allDraftItems | Where-Object { $toReleaseWaybills -contains $_.waybillNo } | ForEach-Object {
    @{ parcelId = $_.parcelId; expectedParcelVersion = $_.parcelVersion }
}

$release = Invoke-Api -Session $dispatcher -Method Post -Path "/staff/delivery-plans/$($draft.id)/releases" -Body @{
    expectedVersion = $draft.version
    items           = @($releaseItems)
} -IdempotencyKey "showcase-release-$($draft.id)"

Write-Host "[7/7] 配送员小陈领件 4 票并演进至在途/失败待返站/已签收..." -ForegroundColor Cyan
$pickupWaybills = @('000726080001', '000726080002', '000726080003', '000726080004')
$pickedByWaybill = @{}
foreach ($wb in $pickupWaybills) {
    $res = Invoke-Api -Session $courier -Method Post -Path '/staff/me/pickups' `
        -Body @{ waybillNo = $wb } -IdempotencyKey "showcase-pick-$wb"
    $pickedByWaybill[$wb] = $res.parcelId
}

# 000726080001 -> 已签收
$null = Invoke-Api -Session $courier -Method Post `
    -Path "/staff/parcels/$($pickedByWaybill['000726080001'])/delivery-results" `
    -IdempotencyKey 'showcase-deliver-000726080001'

# 000726080003 -> 投递失败待返站 (联系不上)
$null = Invoke-Api -Session $courier -Method Post `
    -Path "/staff/parcels/$($pickedByWaybill['000726080003'])/delivery-attempts" `
    -Body @{ reasonCode = 'RECIPIENT_UNREACHABLE' } `
    -IdempotencyKey 'showcase-fail-000726080003'

# 000726080004 -> 投递失败待返站 (门禁/小区受限)
$null = Invoke-Api -Session $courier -Method Post `
    -Path "/staff/parcels/$($pickedByWaybill['000726080004'])/delivery-attempts" `
    -Body @{ reasonCode = 'ACCESS_BLOCKED' } `
    -IdempotencyKey 'showcase-fail-000726080004'

Write-Host ""
Write-Host "=== 演示数据装载完成 (批次 $batchNo / 草案 #$($draft.id)) ===" -ForegroundColor Green
$parcels | ForEach-Object {
    "{0}  [{1}]  {2}" -f $_.waybillNo, $_.target.PadRight(6), $_.address
} | Write-Host
