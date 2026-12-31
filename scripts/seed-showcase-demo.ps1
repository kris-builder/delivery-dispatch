# Loaded by demo.ps1 after validating the isolated Compose project, database and Web port.
if ($MyInvocation.InvocationName -ne '.') {
    throw '请运行 scripts/demo.ps1，先校验演示项目和数据库，再装载合成场景。'
}

function Invoke-ShowcaseSeed {
    param([hashtable]$Config, [switch]$CheckOnly)

    $api = "http://127.0.0.1:$($Config.Port)/api/v1"
    $compose = $Config.Compose
    $batchNo = 'SHOWCASE-JA-2026-01'
    $parcels = @(
        @{ waybillNo = '000726080001'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     recipientName = '张先生'; address = '武汉市江岸区解放大道1288号 万科城3栋902室';     stage = 'DELIVERED'; holder = 'RECIPIENT'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED,COURIER_PICKED_UP,DELIVERED_TO_RECIPIENT' }
        @{ waybillNo = '000726080002'; recipientPhone = '+8610000000101'; street = '中山大道'; community = '天地御江苑'; recipientName = '张先生'; address = '武汉市江岸区中山大道1515号 天地御江苑2栋1601室'; stage = 'OUT_FOR_DELIVERY'; holder = 'WORKER'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED,COURIER_PICKED_UP' }
        @{ waybillNo = '000726080003'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     recipientName = '张先生'; address = '武汉市江岸区解放大道1288号 万科城5栋403室';     stage = 'OUT_FOR_DELIVERY'; holder = 'WORKER'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED,COURIER_PICKED_UP,DELIVERY_FAILED' }
        @{ waybillNo = '000726080004'; recipientPhone = '+8610000000102'; street = '中山大道'; community = '天地御江苑'; recipientName = '李女士'; address = '武汉市江岸区中山大道1515号 天地御江苑6栋1104室'; stage = 'OUT_FOR_DELIVERY'; holder = 'WORKER'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED,COURIER_PICKED_UP,DELIVERY_FAILED' }
        @{ waybillNo = '000726080005'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     recipientName = '张先生'; address = '武汉市江岸区解放大道1288号 万科城1栋2201室';   stage = 'IN_STATION'; holder = 'NETWORK'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED' }
        @{ waybillNo = '000726080006'; recipientPhone = '+8610000000102'; street = '中山大道'; community = '天地御江苑'; recipientName = '李女士'; address = '武汉市江岸区中山大道1515号 天地御江苑1栋802室';  stage = 'IN_STATION'; holder = 'NETWORK'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED' }
        @{ waybillNo = '000726080007'; recipientPhone = '+8610000000101'; street = '解放大道'; community = '万科城';     recipientName = '张先生'; address = '武汉市江岸区解放大道1288号 万科城8栋501室';     stage = 'IN_STATION'; holder = 'NETWORK'; events = 'INBOUND_RECEIVED,HOME_ASSIGNED' }
        @{ waybillNo = '000726080008'; recipientPhone = '+8610000000102'; street = '黄浦大街'; community = '百步亭花园'; recipientName = '李女士'; address = '武汉市江岸区黄浦大街266号 百步亭花园温馨苑4栋301室'; stage = 'IN_STATION'; holder = 'NETWORK'; events = 'INBOUND_RECEIVED,STATION_TRANSFER_AUTHORIZED'; contracted = $true }
    )
    $waybillList = ($parcels | ForEach-Object { "'$($_.waybillNo)'" }) -join ', '

    function Invoke-ShowcaseSql([string]$Sql) {
        $rows = $Sql | docker compose @compose exec -T mysql sh -c 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --default-character-set=utf8mb4 --batch --skip-column-names --user="$MYSQL_USER" "$MYSQL_DATABASE"'
        if ($LASTEXITCODE -ne 0) { throw '演示 MySQL 查询或合成样例写入失败。' }
        $rows
    }

    function Get-ShowcaseState {
        $rows = @(Invoke-ShowcaseSql @"
    SELECT p.waybill_no, p.recipient_phone, p.stage, COALESCE(p.holder_kind, '-'),
           EXISTS (SELECT 1 FROM inbound_expected x JOIN inbound_batch b ON b.id = x.batch_id
                   WHERE x.parcel_id = p.id AND b.source_batch_no = '$batchNo'),
           EXISTS (SELECT 1 FROM inbound_receipt r JOIN inbound_batch b ON b.id = r.batch_id
                   WHERE r.parcel_id = p.id AND b.source_batch_no = '$batchNo' AND r.voided_at IS NULL),
           (p.active_task_event_id IS NOT NULL AND p.task_method='HOME' AND p.task_source='SYNTHETIC'),
           COALESCE((SELECT w.employee_no FROM employee w WHERE w.id = p.assigned_employee_id), '-'),
           COALESCE((SELECT IF(a.status = 'ACTIVE', 'ACTIVE', 'INACTIVE')
                     FROM parcel_authorization a WHERE a.parcel_id = p.id AND a.kind = 'STATION_TRANSFER'), '-'),
           COALESCE((SELECT GROUP_CONCAT(e.event_type ORDER BY e.id) FROM parcel_event e WHERE e.parcel_id = p.id AND e.task_revision IS NULL AND e.occurred_at IS NOT NULL AND e.event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED'), '-'),
           EXISTS (SELECT 1 FROM delivery_action r WHERE r.parcel_id = p.id
                   AND r.row_kind='RESULT' AND r.action_kind='DELIVERED_TO_RECIPIENT'
                    AND r.legacy_proof_ref = '/demo-proof/signoff-sample')
    FROM parcel p JOIN org_unit u ON u.id = p.network_id
    WHERE u.code = 'JIANGAN-DEMO' AND p.waybill_no IN ($waybillList)
    ORDER BY p.waybill_no;
"@)
        if (!$rows.Count) {
            $manifests = Invoke-ShowcaseSql "SELECT COUNT(*) FROM inbound_batch b JOIN org_unit u ON u.id = b.network_id WHERE u.code = 'JIANGAN-DEMO' AND b.source_batch_no = '$batchNo';"
            if ($manifests -eq '0') {
                Write-Host '演示场景未装载。'
                return 'Empty'
            }
        }
        $missing = @()
        $advanced = @()
        foreach ($parcel in $parcels) {
            $line = $rows | Where-Object { $_.StartsWith($parcel.waybillNo + "`t") }
            if (!$line) {
                $missing += $parcel.waybillNo
                Write-Host "$($parcel.waybillNo)  未导入"
                continue
            }
            $wb, $owner, $stage, $holder, $manifested, $received, $agreement, $assigned, $stationAuth, $events, $proof = $line -split "`t"
            Write-Host "$wb  $stage / $holder  实收=$received  负责人=$assigned  驿站授权=$stationAuth  事件=$events"
            $expectedEvents = $parcel.events.Split(',')
            $actualEvents = $events.Split(',')
            if ($expectedEvents | Where-Object { $_ -notin $actualEvents }) {
                $missing += $wb
                continue
            }
            if ($events -ne $parcel.events -or $stage -ne $parcel.stage -or $holder -ne $parcel.holder -or
                (!$parcel.contracted -and $assigned -ne 'courier-chen')) {
                $advanced += $wb
            }
            if ($owner -ne $parcel.recipientPhone -or $manifested -ne '1' -or $received -ne '1' -or
                $agreement -ne '1' -or ($parcel.contracted -and $stationAuth -ne 'ACTIVE') -or ($wb -eq '000726080001' -and $proof -ne '1')) {
                $missing += $wb
            }
        }
        if ($missing.Count) {
            Write-Host "场景部分装载或已有记录与合成约定不符。需核对 $($missing -join ', ')。"
            return 'Partial'
        }
        if ($advanced.Count) {
            Write-Host "场景已装载，以下票已有后续操作或负责人已调整：$($advanced -join ', ')。"
            return 'Advanced'
        }
        Write-Host '场景已装载，8 票全部达到初始里程碑。'
        return 'Ready'
    }

    function Invoke-Api {
        param(
            $Session,
            [string]$Method,
            [string]$Path,
            $Body = $null,
            [string]$IdempotencyKey = '',
            [ValidatePattern('^[0-9]+$')][string]$ResourceId,
            [string]$Query = ''
        )
        $headers = @{}
        if ($Method -ne 'Get') {
            $csrf = Invoke-Api -Session $Session -Method Get -Path '/auth/csrf'
            $headers[$csrf.headerName] = $csrf.token
        }
        if ($IdempotencyKey) {
            $headers['Idempotency-Key'] = $IdempotencyKey
        }
        $params = @{
            Uri        = $api + $Path.Replace('{id}', $ResourceId) + $Query
            Method     = $Method
            WebSession = $Session
            Headers    = $headers
            NoProxy    = $true
            MaximumRedirection = 0
            TimeoutSec = 15
        }
        if ($null -ne $Body) {
            $params['ContentType'] = 'application/json; charset=utf-8'
            $params['Body'] = [Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10))
        }
        try {
            Invoke-RestMethod @params
        } catch {
            $status = $_.Exception.Response.StatusCode.value__
            $failure = if ($status) { "$Method $Path 返回 HTTP $status。" } else { "$Method $Path 未收到 HTTP 响应。" }
            # Smoke captures the information stream while keeping request and response errors private.
            Write-Host $failure
            throw $failure
        }
    }

    function Login-Employee([string]$loginName, [string]$password) {
        $session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
        $res = Invoke-Api -Session $session -Method Post -Path '/employee-auth/login' -Body @{
            loginName = $loginName
            password  = $password
        }
        if ($res.mustChangePassword) {
            throw "账号 $loginName 需要先修改密码。请检查所选合成演示库及账号配置。"
        }
        return $session
    }

    function To-Utf8HexLiteral([string]$Value) {
        $bytes = [Text.Encoding]::UTF8.GetBytes($Value)
        $hex = [BitConverter]::ToString($bytes).Replace('-', '')
        return "CONVERT(X'$hex' USING utf8mb4)"
    }

    $before = Get-ShowcaseState
    if ($CheckOnly) {
        if ($before -eq 'Partial') { throw '场景部分装载。请使用 demo.ps1 -Action Reset 创建新场景。' }
        return
    }
    if ($before -in @('Ready', 'Advanced')) { return }
    if ($before -eq 'Partial') {
        throw '场景部分装载，停止写入。请使用 demo.ps1 -Action Reset 创建新场景，旧卷会保留。'
    }

    Write-Host "[1/6] 登录江岸合成员工..."
    $dispatcher = Login-Employee 'dispatcher-zhou' $Config.Password
    $operator   = Login-Employee 'operator-xu' $Config.Password
    $courier    = Login-Employee 'courier-chen' $Config.Password

    Write-Host "[2/6] 配置片区路由规则..." -ForegroundColor Cyan
    $areas = (Invoke-Api -Session $dispatcher -Method Get -Path '/staff/areas').items
    $eastArea = $areas | Where-Object code -eq 'EAST' | Select-Object -First 1
    $westArea = $areas | Where-Object code -eq 'WEST' | Select-Object -First 1
    if (!$eastArea -or !$westArea) { throw '未找到江岸东/西片区。' }

    $existingRules = (Invoke-Api -Session $dispatcher -Method Get -Path '/staff/area-rules' -Query '?pageSize=100').items
    $desiredRules = @(
        @{ street = '解放大道'; community = '万科城';     areaId = $eastArea.id }
        @{ street = '中山大道'; community = '天地御江苑'; areaId = $eastArea.id }
        @{ street = '黄浦大街'; community = '百步亭花园'; areaId = $westArea.id }
    )
    foreach ($r in $desiredRules) {
        $matching = $existingRules | Where-Object { $_.street -eq $r.street -and $_.community -eq $r.community }
        if ($matching) {
            if ($matching.areaId -ne $r.areaId -or !$matching.active) {
                throw "已有路由规则与演示不符（$($r.street) / $($r.community)）。请使用 Reset 创建新场景。"
            }
            continue
        }
        $null = Invoke-Api -Session $dispatcher -Method Post -Path '/staff/area-rules' -Body $r
    }

    Write-Host "[3/6] 导入真实感演示入站清单（8 票）..." -ForegroundColor Cyan
    $batch = Invoke-Api -Session $dispatcher -Method Post -Path '/staff/inbound-batches' -Body @{
        targetNetworkCode = 'JIANGAN-DEMO'
        sourceBatchNo     = $batchNo
        parcels           = $parcels | ForEach-Object {
            @{
                waybillNo      = $_.waybillNo
                recipientPhone = $_.recipientPhone
                recipientName  = $_.recipientName
                street         = $_.street
                community      = $_.community
                address        = $_.address
            }
        }
    }

    Write-Host "[4/6] 写入演示上门履约约定（实收自动分配前须有约定）..." -ForegroundColor Cyan
    $beijingNow = [DateTimeOffset]::UtcNow.ToOffset([TimeSpan]::FromHours(8))
    $nowSql = $beijingNow.ToString('yyyy-MM-dd HH:mm:ss')
    $caseLines = ($parcels | ForEach-Object {
        "WHEN '$($_.waybillNo)' THEN $(To-Utf8HexLiteral $_.address)"
    }) -join "`n"
    $agreementSql = @"
    START TRANSACTION;
    INSERT INTO parcel_event (parcel_id,event_type,actor_employee_id,actor_unit_id,occurred_at,details,
                              task_method,task_home_address,task_source,task_confirmed_employee_id,
                              task_confirmed_at,task_revision,task_source_batch_id,task_network_id)
    SELECT p.id,'TASK_SNAPSHOT_SYNTHETIC',b.imported_by,p.network_id,'$nowSql',JSON_OBJECT(),
           'HOME',
           CASE p.waybill_no
    $caseLines
           END,
           'SYNTHETIC',b.imported_by,'$nowSql',0,b.id,p.network_id
    FROM parcel p JOIN org_unit u ON p.network_id=u.id
    JOIN inbound_expected x ON x.parcel_id=p.id
    JOIN inbound_batch b ON b.id=x.batch_id AND b.network_id=p.network_id
    WHERE u.code='JIANGAN-DEMO' AND b.source_batch_no='$batchNo'
      AND p.waybill_no IN ($waybillList) AND p.stage='EXPECTED' AND p.active_task_event_id IS NULL
      AND NOT EXISTS (SELECT 1 FROM parcel_event old WHERE old.parcel_id=p.id AND old.task_revision IS NOT NULL);
    UPDATE parcel p JOIN parcel_event e ON e.parcel_id=p.id AND e.event_type='TASK_SNAPSHOT_SYNTHETIC'
        JOIN inbound_batch b ON b.id=e.task_source_batch_id AND b.network_id=p.network_id
    SET p.active_task_event_id=e.id,p.task_revision=e.task_revision,p.task_method=e.task_method,
        p.task_home_address=e.task_home_address,p.task_source=e.task_source,
        p.task_confirmed_employee_id=e.task_confirmed_employee_id,p.task_confirmed_at=e.task_confirmed_at
    WHERE b.source_batch_no='$batchNo' AND p.waybill_no IN ($waybillList)
      AND p.stage='EXPECTED' AND p.active_task_event_id IS NULL;
    COMMIT;
"@

    $null = Invoke-ShowcaseSql $agreementSql

    Write-Host "[5/6] 操作员扫码实收全批次 8 票（上门件按片区自动分配负责人，无需草案发布）..." -ForegroundColor Cyan
    foreach ($p in $parcels) {
        $null = Invoke-Api -Session $operator -Method Post -Path '/staff/inbound-batches/{id}/receipts' -ResourceId $batch.id `
            -Body @{ waybillNo = $p.waybillNo } -IdempotencyKey "showcase-in-$($p.waybillNo)"
    }

    Write-Host "[6/6] 配送员小陈领件 4 票并演进至在途/受阻仍手持/已签收..." -ForegroundColor Cyan
    $pickupWaybills = @('000726080001', '000726080002', '000726080003', '000726080004')
    $pickedByWaybill = @{}
    $pickupEvents = @{}
    foreach ($wb in $pickupWaybills) {
        $res = Invoke-Api -Session $courier -Method Post -Path '/staff/me/pickups' `
            -Body @{ waybillNo = $wb } -IdempotencyKey "showcase-pick-$wb"
        $pickedByWaybill[$wb] = $res.parcelId
        $pickupEvents[$wb] = $res.receivedEventId
    }

    # 000726080001 -> 已签收
    $null = Invoke-Api -Session $courier -Method Post `
        -Path '/staff/parcels/{id}/delivery-results' -ResourceId $pickedByWaybill['000726080001'] `
        -Body @{ receivedEventId = $pickupEvents['000726080001']; signType = 'SELF' } `
        -IdempotencyKey 'showcase-deliver-000726080001'

    # 000726080003 -> 派送受阻仍手持 (联系不上，可稍后再试或本人扫码交回)
    $null = Invoke-Api -Session $courier -Method Post `
        -Path '/staff/parcels/{id}/delivery-attempts' -ResourceId $pickedByWaybill['000726080003'] `
        -Body @{ receivedEventId = $pickupEvents['000726080003']; reasonCode = 'RECIPIENT_UNREACHABLE' } `
        -IdempotencyKey 'showcase-fail-000726080003'

    # 000726080004 -> 派送受阻仍手持 (门禁/小区受限)
    $null = Invoke-Api -Session $courier -Method Post `
        -Path '/staff/parcels/{id}/delivery-attempts' -ResourceId $pickedByWaybill['000726080004'] `
        -Body @{ receivedEventId = $pickupEvents['000726080004']; reasonCode = 'ACCESS_BLOCKED' } `
        -IdempotencyKey 'showcase-fail-000726080004'

    # The sample URL is attached only to the real result created by this exact synthetic operation.
    $null = Invoke-ShowcaseSql @"
    UPDATE delivery_action r
    JOIN parcel p ON p.id = r.parcel_id
    JOIN org_unit u ON u.id = p.network_id AND u.code = 'JIANGAN-DEMO'
    JOIN parcel_event e ON e.id = r.event_id
    JOIN operation_receipt o ON o.id = e.operation_receipt_id
    SET r.legacy_proof_ref = '/demo-proof/signoff-sample'
    WHERE p.waybill_no = '000726080001' AND p.recipient_phone = '+8610000000101'
      AND r.row_kind='RESULT' AND r.action_kind = 'DELIVERED_TO_RECIPIENT' AND o.operation_key = 'showcase-deliver-000726080001'
      AND r.proof_id IS NULL AND NULLIF(TRIM(r.legacy_proof_ref), '') IS NULL;
"@

    if ((Get-ShowcaseState) -ne 'Ready') {
        throw '造数结束后场景未达到全部约定里程碑，请查看上方逐票证据。'
    }
}
