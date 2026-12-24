import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { parse } from 'vue/compiler-sfc'

function templateOf(filename) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

test('待送件的成功操作直接调用现有投递登记入口', () => {
  const button = templateOf('CourierWorkbenchPanel.vue').match(/<button\b[^>]*>[^<]*确认代收[^<]*确认交给收件人[^<]*<\/button>/)?.[0]
  assert.match(button ?? '', /@click="startDelivery\(item, null\)"/)
})

test('操作员查询入口挂载真实片区查询并透传会话失效', () => {
  const operator = templateOf('App.vue').split('v-else-if="isOperator && employee"')[1]?.split('</PhoneShell>')[0]
  const query = operator?.match(/<details id="op-lookup"[^>]*>([\s\S]*?)<\/details>/)?.[1]
  const panel = query?.match(/<StationQueryPanel\b[\s\S]*?\/>/)?.[0]
  assert.match(panel ?? '', /:dispatcher="false"/)
  assert.match(panel, /@session-expired="sessionExpired"/)
})
