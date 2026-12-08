import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { parse } from 'vue/compiler-sfc'
import {
  BUCKETS, bucketOf, buildBuckets, eventTitle, filterRows, stageMeta,
} from '../src/parcelBoard.ts'

function templateOf(filename) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

const row = (waybillNo, bucket) => ({
  parcelId: waybillNo,
  waybillNo,
  bucket,
  stageLabel: stageMeta(bucket).label,
  tone: stageMeta(bucket).tone,
  latestTitle: eventTitle(null),
  latestAt: null,
  areaName: '东片区',
  inboundLabel: '已入站',
})

test('状态桶归类：隔离与退回优先于履约事件', () => {
  assert.equal(bucketOf('QUARANTINED', 'COURIER_PICKED_UP'), 'EXCEPTION')
  assert.equal(bucketOf('RETURNED_UPSTREAM', null), 'EXCEPTION')
  assert.equal(bucketOf('RECEIVED', 'COURIER_PICKED_UP'), 'OUT_FOR_DELIVERY')
  assert.equal(bucketOf('RECEIVED', 'DELIVERY_FAILED'), 'PENDING_STATION_RETURN')
  assert.equal(bucketOf('RECEIVED', 'DELIVERED_TO_RECIPIENT'), 'DELIVERED')
  assert.equal(bucketOf('RECEIVED', 'STATION_PICKUP_READY'), 'DELIVERED')
  assert.equal(bucketOf('RECEIVED', 'INBOUND_RECEIVED'), 'IN_STATION')
  assert.equal(bucketOf('EXPECTED', null), 'IN_STATION')
})

test('状态桶计数与过滤保持封闭枚举顺序', () => {
  const rows = [row('1', 'IN_STATION'), row('2', 'IN_STATION'), row('3', 'DELIVERED'), row('4', 'EXCEPTION')]
  const buckets = buildBuckets(rows)
  assert.deepEqual(buckets.map(item => item.key), BUCKETS.map(item => item.key))
  assert.deepEqual(buckets.map(item => item.count), [4, 2, 0, 0, 1, 1])
  assert.deepEqual(filterRows(rows, 'IN_STATION').map(item => item.waybillNo), ['1', '2'])
  assert.deepEqual(filterRows(rows, 'all').length, 4)
  assert.deepEqual(filterRows(rows, 'OUT_FOR_DELIVERY'), [])
})

test('节点标题人话化且未知类型兜底', () => {
  assert.equal(eventTitle('INBOUND_RECEIVED'), '包裹到达派送网点')
  assert.equal(eventTitle('DELIVERY_FAILED'), '本次派送未成功')
  assert.equal(eventTitle('SOMETHING_NEW'), '暂无可公开的进度')
  assert.equal(eventTitle(null), '暂无可公开的进度')
})

test('运单视图为状态桶 + 主表 + 侧滑详情结构', () => {
  const template = templateOf('ParcelBoardPanel.vue')
  assert.match(template, /v-for="item in buckets"/)
  assert.match(template, /class="board-table"/)
  assert.match(template, /role="dialog"/)
  assert.match(template, /aria-label="关闭详情"/)
  assert.match(template, /class="drawer-overlay"/)
  assert.match(template, /class="board-drawer"/)
  assert.match(template, /skeleton-stack/)
})

test('运单工作台对接真实逐票查询而非演示造数', () => {
  const source = readFileSync(new URL('../src/ParcelBoardPanel.vue', import.meta.url), 'utf8')
  assert.match(source, /\/staff\/inbound-batches/)
  assert.match(source, /\/staff\/parcels\?waybillNo=/)
  assert.doesNotMatch(source, /DEMO_ROWS|demoRows/)
})

test('PC 控制台为对象式单视图切换且概览指标可直达状态桶', () => {
  const template = templateOf('App.vue')
  assert.match(template, /v-if="consoleView === 'overview'"/)
  assert.match(template, /v-else-if="consoleView === 'parcels'"/)
  assert.match(template, /:initial-bucket="boardBucket"/)
  assert.match(template, /gotoConsole\('parcels', 'IN_STATION'\)/)
  assert.match(template, /gotoConsole\('parcels', 'PENDING_STATION_RETURN'\)/)
  const side = template.split('<nav class="side-nav"')[1]?.split('</nav>')[0]
  assert.match(side ?? '', /<button type="button"[^>]*>运单<\/button>/)
  assert.doesNotMatch(side ?? '', /<a href="#console-/)
})