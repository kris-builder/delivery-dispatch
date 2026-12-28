import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { parse } from 'vue/compiler-sfc'
import { fallbackReasonText, holderText, parseSseChunk } from '../src/supportStream.ts'

function templateOf(filename) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

test('SSE 分块解析：跨 chunk 的事件边界与多 data 行', () => {
  const first = parseSseChunk('event: meta\ndata: {"parcelId":"1","traceId":"T1"}\n\nevent: delta\ndata: {"text":"你')
  assert.equal(first.events.length, 1)
  assert.equal(first.events[0].event, 'meta')
  assert.deepEqual(JSON.parse(first.events[0].data), { parcelId: '1', traceId: 'T1' })
  const second = parseSseChunk(first.rest + '好"}\n\nevent: done\ndata: {"answer":"你好","degraded":false}\n\n')
  assert.equal(second.events.length, 2)
  assert.equal(second.events[1].event, 'done')
  assert.equal(JSON.parse(second.events[1].data).answer, '你好')
  assert.equal(second.rest, '')
})

test('SSE 解析保留未完成片段，不丢字', () => {
  const { events, rest } = parseSseChunk('event: delta\ndata: {"text":"半')
  assert.equal(events.length, 0)
  assert.equal(rest, 'event: delta\ndata: {"text":"半')
})

test('降级原因映射人话，未知原因兜底', () => {
  assert.match(fallbackReasonText('TIMEOUT'), /超时/)
  assert.match(fallbackReasonText('AGENT_DEGRADED'), /降级/)
  assert.match(fallbackReasonText(null), /人工核实/)
  assert.match(fallbackReasonText('SOMETHING_NEW'), /人工核实/)
})

test('保管方人话映射', () => {
  assert.equal(holderText('COURIER'), '配送员')
  assert.equal(holderText('PICKUP_STATION'), '驿站')
  assert.equal(holderText(null), '网点')
})

test('AI 抽屉展示预设问题、流式光标、依据折叠与人工核实卡', () => {
  const template = templateOf('AiChatPanel.vue')
  const source = readFileSync(new URL('../src/AiChatPanel.vue', import.meta.url), 'utf8')
  for (const preset of ['还要多久送到', '现在谁在保管', '为什么显示未妥投']) {
    assert.ok(source.includes(preset), preset)
  }
  assert.match(template, /v-for="preset in PRESETS"/)
  assert.match(template, /v-if="msg\.streaming"/)
  assert.match(template, /回复依据 · 履约事实/)
  assert.match(template, /复制核实摘要/)
  assert.match(template, /tel:/)
  assert.match(template, /maxlength="500"/)
  assert.match(template, /role="dialog"/)
  assert.match(template, /aria-label="关闭客服"/)
})

test('AI 抽屉对接真实 Stage 8 接口而非本地话术', () => {
  const source = readFileSync(new URL('../src/AiChatPanel.vue', import.meta.url), 'utf8')
  assert.match(source, /streamSupport\(props\.parcelId/)
  assert.match(source, /askSupport\(props\.parcelId/)
  assert.doesNotMatch(source, /CS-DEMO-/)
  assert.doesNotMatch(source, /setInterval/)
})

test('收件人页以抽屉形态挂载 AI 客服并传 parcelId', () => {
  const template = templateOf('RecipientPage.vue')
  assert.match(template, /<Transition name="drawer">/)
  assert.match(template, /:parcel-id="chatParcelId"/)
  assert.match(template, /class="drawer-overlay"/)
  assert.doesNotMatch(template, /AI 客服（演示）/)
})
test('收件页对接真实身份、取件码、送货要求与联系入口', () => {
  const template = templateOf('RecipientPage.vue')
  for (const field of ['recipientName', 'maskedPhone', 'address', 'actorName', 'actorRole',
    'pickupCode', 'homeOnly', 'contactName', 'businessPhone']) {
    assert.ok(template.includes(field), field)
  }
  assert.doesNotMatch(template, /timeWindow|leaveAtDoor|contactPreference|UTC\+08:00|node-raw/)
  assert.match(template, /复制取件码/)
  assert.match(template, /运单号与收件手机号/)
  assert.match(templateOf('DeliveryOutcomePanel.vue'), /签收凭证/)
})
