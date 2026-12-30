import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'

class MockApiError extends Error {
  constructor(message, status, code = null) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

function loadPanel(api) {
  const filename = 'DeliveryProblemsPanel.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename })
  assert.deepEqual(errors, [])
  const { content } = compileScript(descriptor, { id: 'delivery-problems-panel' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  let mounted = () => {}
  const deliverySource = readFileSync(new URL('../src/courierDeliveryApi.ts', import.meta.url), 'utf8')
  const deliveryModule = ts.transpileModule(deliverySource, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const deliveryApi = {}
  const deps = {
    vue: { ...vue, onMounted: fn => { mounted = fn }, onUnmounted: () => {} },
    './api': { ApiError: MockApiError, ...api },
    './courierDeliveryApi': deliveryApi,
  }
  new Function('require', 'exports', deliveryModule.outputText)(name => deps[name], deliveryApi)
  const exports = {}
  new Function('require', 'exports', outputText)(name => {
    assert.ok(Object.hasOwn(deps, name), 'unexpected import: ' + name)
    return deps[name]
  }, exports)
  const panel = exports.default.setup({}, { emit: () => {}, expose: () => {} })
  return { panel, mounted }
}

const problem = (id, wb, reason = 'RECIPIENT_UNREACHABLE') => ({
  exceptionId: id, waybillNo: wb, status: 'OPEN', discoveredPhase: 'OUT_FOR_DELIVERY',
  discoveredAt: '2026-12-30T09:00:00+08:00', assignedWorkerId: '3', workerName: '陈立', lastReason: reason,
})
const resolveOk = (item, note) => ({
  exceptionId: item.exceptionId, parcelId: '101', waybillNo: item.waybillNo, status: 'RESOLVED',
  resolvedBy: '7', resolvedAt: '2026-12-30T10:00:00+08:00', eventId: '901', note,
})

test('挂载加载问题列表，按运单号/原因/负责人筛选', async () => {
  const items = [problem('1', '000726090001'), problem('2', '000726090002', 'WRONG_ADDRESS')]
  const { panel, mounted } = loadPanel({ async requestJson() { return items } })
  mounted()
  await new Promise(resolve => setTimeout(resolve, 10))
  assert.equal(panel.items.value.length, 2)
  assert.equal(panel.visibleItems.value.length, 2)
  panel.keyword.value = '000726090002'
  assert.equal(panel.visibleItems.value.length, 1)
  panel.keyword.value = '地址错误'
  assert.equal(panel.visibleItems.value.length, 1)
  assert.equal(panel.visibleItems.value[0].waybillNo, '000726090002')
  panel.keyword.value = '陈立'
  assert.equal(panel.visibleItems.value.length, 2)
  panel.keyword.value = '不存在'
  assert.equal(panel.visibleItems.value.length, 0)
})

test('记录处理结果带幂等键，成功后刷新并通知；空结果不提交', async () => {
  let items = [problem('1', '000726090001')]
  const posts = []
  const emitted = []
  const filename = 'DeliveryProblemsPanel.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: 'p' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const deliverySource = readFileSync(new URL('../src/courierDeliveryApi.ts', import.meta.url), 'utf8')
  const deliveryApi = {}
  const deps = {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': {
      ApiError: MockApiError,
      async requestJson() { return items },
      async postJson(path, body, options) {
        posts.push({ path, body, key: options.operationKey })
        items = []
        return resolveOk(problem('1', '000726090001'), body.resultNote)
      },
    },
    './courierDeliveryApi': deliveryApi,
  }
  new Function('require', 'exports', ts.transpileModule(deliverySource, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText)(name => deps[name], deliveryApi)
  const exports = {}
  new Function('require', 'exports', outputText)(name => deps[name], exports)
  const panel = exports.default.setup({}, { emit: (event, ...args) => emitted.push([event, ...args]), expose: () => {} })
  await panel.load()
  // 空结果不提交。
  await panel.resolve(panel.items.value[0])
  assert.equal(posts.length, 0)
  panel.notes.value['1'] = '已联系收件人，约定今日再次派送'
  await panel.resolve(panel.items.value[0])
  assert.equal(posts.length, 1)
  assert.equal(posts[0].path, '/staff/delivery-problems/1/resolve')
  assert.equal(posts[0].body.resultNote, '已联系收件人，约定今日再次派送')
  assert.ok(posts[0].key)
  assert.equal(panel.items.value.length, 0)
  assert.deepEqual(emitted.find(e => e[0] === 'resolved'), ['resolved', '000726090001'])
})

test('网络抖动保留原键重试；已被处理 409 刷新；401 通知会话过期', async () => {
  let items = [problem('1', '000726090001')]
  const posts = []
  let failFirst = true
  const emitted = []
  const filename = 'DeliveryProblemsPanel.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: 'p2' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const deliverySource = readFileSync(new URL('../src/courierDeliveryApi.ts', import.meta.url), 'utf8')
  const deliveryApi = {}
  const deps = {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': {
      ApiError: MockApiError,
      async requestJson() { return items },
      async postJson(path, body, options) {
        posts.push({ path, body, key: options.operationKey })
        if (failFirst) { failFirst = false; throw new Error('network reset') }
        return resolveOk(problem('1', '000726090001'), body.resultNote)
      },
    },
    './courierDeliveryApi': deliveryApi,
  }
  new Function('require', 'exports', ts.transpileModule(deliverySource, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText)(name => deps[name], deliveryApi)
  const exports = {}
  new Function('require', 'exports', outputText)(name => deps[name], exports)
  const panel = exports.default.setup({}, { emit: (event, ...args) => emitted.push([event, ...args]), expose: () => {} })
  await panel.load()
  panel.notes.value['1'] = '已联系收件人'
  await panel.resolve(panel.items.value[0])
  assert.ok(panel.pending.value)
  assert.match(panel.feedback.value, /结果待确认/)
  const firstKey = posts[0].key
  // 重试沿用原键。
  await panel.resolve(panel.items.value[0])
  assert.equal(posts[1].key, firstKey)
  assert.equal(panel.pending.value, null)

  // 409 已被处理：刷新列表，不保留 pending。
  failFirst = false
  items = [problem('2', '000726090002')]
  await panel.load()
  const origPost = deps['./api'].postJson
  deps['./api'].postJson = async () => { throw new MockApiError('已被处理', 409, 'EXCEPTION_ALREADY_RESOLVED') }
  panel.notes.value['2'] = '核实完成'
  await panel.resolve(panel.items.value[0])
  assert.equal(panel.pending.value, null)
  assert.match(panel.feedback.value, /已被处理/)
  deps['./api'].postJson = origPost

  // 401 通知会话过期。
  deps['./api'].postJson = async () => { throw new MockApiError('会话过期', 401) }
  items = [problem('3', '000726090003')]
  await panel.load()
  panel.notes.value['3'] = '处理'
  await panel.resolve(panel.items.value[0])
  assert.ok(emitted.some(e => e[0] === 'sessionExpired'))
})