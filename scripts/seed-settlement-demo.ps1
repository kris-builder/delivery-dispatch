param(
    [Parameter(Mandatory)] [ValidateRange(1, 65535)] [int]$ApiPort,
    [string]$DemoPassword = $(if ($env:DELIVERY_DEMO_TEMPORARY_PASSWORD) { $env:DELIVERY_DEMO_TEMPORARY_PASSWORD } else { 'Demo1234!' })
)

$ErrorActionPreference = 'Stop'
$api = "http://127.0.0.1:$ApiPort/api/v1"

function Submit-Api($Session, [string]$Path, [hashtable]$Body, [string]$OperationKey) {
    $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $Session -TimeoutSec 15
    $headers = @{ $csrf.headerName = $csrf.token }
    if ($OperationKey) {
        $headers['Idempotency-Key'] = $OperationKey
    }
    Invoke-RestMethod "$api$Path" -Method Post -WebSession $Session -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -TimeoutSec 15 `
        -Body ([Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Compress)))
}

# Run after the showcase parcels have been loaded in the isolated demo environment.
$dispatcher = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$courier = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$dispatcherInfo = Submit-Api $dispatcher '/employee-auth/login' @{ loginName = 'dispatcher-zhou'; password = $DemoPassword }
$courierInfo = Submit-Api $courier '/employee-auth/login' @{ loginName = 'courier-chen'; password = $DemoPassword }
if ($dispatcherInfo.mustChangePassword -or $courierInfo.mustChangePassword -or !$courierInfo.workerId -or
    $dispatcherInfo.unitId -ne $courierInfo.unitId) {
    throw '请先启动演示配置并装载演示运单，确认调度员与配送员属于同一网点。'
}

$fee = Submit-Api $dispatcher '/staff/settlement/accrue' @{ waybillNo = '000726080001'; amount = '2.40' } 'showcase-ledger-fee-001'
$penalty = Submit-Api $dispatcher '/staff/settlement/penalties' @{
    waybillNo = '000726080007'
    workerId = $courierInfo.workerId
    amount = '3.00'
    remark = '合成扣减与申诉冲正样例'
} 'showcase-ledger-penalty-007'
$reversal = Submit-Api $dispatcher "/staff/settlement/appeals/$($penalty.id)/approve" @{} 'showcase-ledger-reversal-007'

@($fee, $penalty, $reversal) | Select-Object waybillNo, bizType, businessDate, amount, currency, id, refLedgerId
