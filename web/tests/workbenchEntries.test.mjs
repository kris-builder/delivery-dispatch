import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { parse } from 'vue/compiler-sfc'

function templateOf(filename) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

test('待送件的成功操作直接调用现有投递登记入口', () => {
  const button = templateOf('CourierWorkbenchPanel.vue').match(/<button\b[^>]*>[^<]*确认代收[^<]*确认送达[^<]*<\/button>/)?.[0]
  assert.match(button ?? '', /@click="startDelivery\(item, null\)"/)
})

test('操作员保留扫码、补分、问题和交接，单票核对折叠在异常作业内', () => {
  const operator = templateOf('App.vue').split('v-else-if="isOperator && employee"')[1]?.split('</PhoneShell>')[0] ?? ''
  for (const panel of ['InboundBatchPanel', 'AreaAssignmentPanel', 'DeliveryProblemsPanel', 'TransferHandoverPanel']) {
    assert.ok(operator.includes('<' + panel), panel)
  }
  assert.match(operator, /<details class="op-check">[\s\S]*?<WaybillLookupPanel[^>]*@session-expired="sessionExpired"/)
  assert.match(operator, /<WaybillLookupPanel[^>]*:key="employee.employeeId"/)
  assert.doesNotMatch(operator, /SortCreditsPanel|StationQueryPanel|op-lookup|gotoOperatorTab\('lookup'\)/)
  const courier = templateOf('App.vue').split('v-if="isCourier && employee"')[1]?.split('</PhoneShell>')[0] ?? ''
  assert.match(courier, /<CourierWorkbenchPanel/)
  for (const mobile of [operator, courier]) {
    assert.match(mobile, /<details[^>]+@toggle="toggleMyWorkload">[\s\S]*?<summary>我的作业量<\/summary>[\s\S]*?<WorkloadPanel v-if="myWorkloadOpen" @session-expired="sessionExpired"/)
  }
  assert.doesNotMatch(courier, /SettlementLedgerPanel|本人派费流水/)
})
