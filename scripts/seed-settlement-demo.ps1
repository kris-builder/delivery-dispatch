#Requires -Version 7.0
param(
    [ValidateRange(1, 65535)] [int]$ApiPort,
    [string]$EnvFile,
    [string]$DemoPassword
)

$ErrorActionPreference = 'Stop'
if ($EnvFile) {
    $config = ConvertFrom-StringData (Get-Content -LiteralPath $EnvFile -Encoding utf8 -Raw)
    $configuredPort = 0
    if (![int]::TryParse($config.WEB_HOST_PORT, [ref]$configuredPort) -or
        $configuredPort -lt 1 -or $configuredPort -gt 65535 -or
        ($ApiPort -and $ApiPort -ne $configuredPort) -or
        !$config.DELIVERY_DEMO_TEMPORARY_PASSWORD -or $PSBoundParameters.ContainsKey('DemoPassword')) {
        throw '请使用 demo.ps1 生成的场景配置。端口须与配置一致，密码由配置读取。'
    }
    $ApiPort = $configuredPort
    $DemoPassword = $config.DELIVERY_DEMO_TEMPORARY_PASSWORD
}
if (!$ApiPort) { throw '请指定 -EnvFile 或 -ApiPort。' }
if (!$DemoPassword) { $DemoPassword = $env:DELIVERY_DEMO_TEMPORARY_PASSWORD ?? 'Demo1234!' }
$api = "http://127.0.0.1:$ApiPort/api/v1"

function Submit-Api($Session, [string]$Path, [hashtable]$Body, [string]$OperationKey) {
    $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $Session -NoProxy -TimeoutSec 15
    $headers = @{ $csrf.headerName = $csrf.token }
    if ($OperationKey) {
        $headers['Idempotency-Key'] = $OperationKey
    }
    Invoke-RestMethod "$api$Path" -Method Post -WebSession $Session -NoProxy -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -TimeoutSec 15 `
        -Body ([Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Compress)))
}

# 只读查看 demo.ps1 合成运单已有派费；旧演示卷可能存在历史人工入账或对账补记，不验证当前默认费率。
$dispatcher = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$dispatcherInfo = Submit-Api $dispatcher '/employee-auth/login' @{ loginName = 'dispatcher-zhou'; password = $DemoPassword }
if ($dispatcherInfo.mustChangePassword -or !$dispatcherInfo.unitId) {
    throw '请先启动演示配置并装载演示运单。'
}

$waybill = '000726080001'
$fees = @()
for ($attempt = 0; $attempt -lt 10; $attempt++) {
    $ledger = Invoke-RestMethod "$api/staff/settlement/ledger?waybillNo=$waybill" -WebSession $dispatcher -NoProxy -TimeoutSec 15
    $fees = @($ledger.items | Where-Object bizType -in 'DELIVERY_FEE', 'RECONCILE_COMPENSATION')
    if ($fees.Count -gt 0) { break }
    Start-Sleep -Seconds 1
}
if ($fees.Count -ne 1) {
    throw "未查到唯一派费流水（运单 $waybill）。请检查实际妥投事件与 Outbox；若是已结束业务日的漏账，在工作台执行对账补记。"
}
$fees | Select-Object waybillNo, bizType, businessDate, amount, currency, id, sourceEventId, operatorAccountId, @{
    Name = 'recordType'
    Expression = {
        if ($_.bizType -eq 'RECONCILE_COMPENSATION') { '既有对账补记（历史费用）' }
        elseif ($_.operatorAccountId) { '历史人工入账（既有金额）' }
        elseif ($_.sourceEventId) { '事件关联派费（未核验是否为当前默认费率）' }
        else { '既有派费（未核验来源或默认费率）' }
    }
}
