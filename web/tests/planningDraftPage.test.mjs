import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'
import * as stationTime from '../src/stationTime.ts'

test('调整已保存后，候选人刷新失败单独提示', async () => {
  const draft = { id: '7', version: '0', evaluatedAt: '2026-11-25T08:00:00+08:00' }
  const saved = { ...draft, version: '1' }
  let visibleAtRefresh
  async function requestJson(path, options) {
    if (path === '/auth/csrf') return { headerName: 'X-CSRF-TOKEN', token: 'test' }
    if (path === '/staff/delivery-plans/7') {
      assert.equal(options.method, 'PATCH')
      assert.equal(JSON.parse(options.body).expectedVersion, '0')
      return saved
    }
    assert.match(path, /\/support-workers\?/)
    visibleAtRefresh = { version: page.draft.value.version, status: page.status.value }
    throw new Error('暂时无法连接')
  }

  const page = loadPage({ requestJson })

  page.draft.value = draft
  page.selected.value = ['12']
  page.supportWorkerId.value = '21'
  page.reason.value = '东区临时支援'

  await page.assignSupport()
  assert.deepEqual(visibleAtRefresh, { version: '1', status: '调整已保存。' })
  assert.equal(page.status.value, '调整已保存。')
  assert.match(page.error.value, /候选人刷新失败.*暂时无法连接/)
  assert.equal(page.busy.value, false)
})

test('发布结果未知时，以相同键和票件版本重试', async () => {
  const draft = { id: '7', version: '0', groups: [{ items: [
    { parcelId: '12', waybillNo: '00012', parcelVersion: '3', proposedWorkerName: '陈立', hasAgreementSnapshot: true },
    { parcelId: '15', waybillNo: '00015', parcelVersion: '4', proposedWorkerName: '陈立', hasAgreementSnapshot: true },
  ] }] }
  const result = { planVersion: '1', items: [{ parcelId: '12', waybillNo: '00012' }] }
  const requests = []
  const page = loadPage({
    async postJson(path, body, options) {
      assert.equal(path, '/staff/delivery-plans/7/releases')
      requests.push({ body, key: options.operationKey })
      if (requests.length === 1) throw new Error('连接中断')
      return result
    },
    async requestJson(path) {
      if (path === '/staff/delivery-plans/7') return { ...draft, version: '1' }
      return { items: [], total: 0 }
    },
  })
  page.draft.value = draft
  page.selected.value = ['12']
  await page.publishSelected()
  assert.match(page.error.value, /结果待确认/)
  await page.publishSelected()
  assert.equal(requests.length, 2)
  assert.ok(requests[0].key)
  assert.deepEqual(requests[0].body, { expectedVersion: '0', items: [{ parcelId: '12', expectedParcelVersion: '3' }] })
  assert.deepEqual(requests[1], requests[0])
  assert.equal(page.draft.value.version, '1')
  assert.deepEqual(page.releaseResult.value, result)
})

test('草案页隐藏包裹版本列并以最近草案列表替代手工编号', async () => {
  const source = readFileSync(new URL('../src/PlanningDraftPage.vue', import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename: 'PlanningDraftPage.vue' })
  const template = descriptor.template.content
  assert.doesNotMatch(template, /包裹版本/, '工程术语包裹版本不应作为表格列暴露')
  assert.match(template, /最近草案/)
  assert.match(template, /openRecent/)

  const page = loadPage({
    async requestJson(path) {
      if (path === '/staff/delivery-plans/9') return { id: '9', version: '0', groups: [] }
      if (path.includes('/support-workers')) return { items: [], total: 0 }
      if (path === '/staff/delivery-plans?limit=10') return []
      throw new Error('unexpected ' + path)
    },
  })
  await page.openRecent('9')
  assert.equal(page.draft.value.id, '9')
  assert.equal(page.reopenId.value, '9')
})

function loadPage(api) {
  const filename = 'PlanningDraftPage.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename })
  assert.deepEqual(errors, [])
  const { content } = compileScript(descriptor, { id: 'planning-draft-page' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const dependencies = {
    vue: { ...vue, onMounted: () => {} },
    './api': { ApiError: class ApiError extends Error {}, ...api },
    './stationTime': stationTime,
  }
  const exports = {}
  new Function('require', 'exports', outputText)((name) => {
    assert.ok(Object.hasOwn(dependencies, name), 'unexpected import: ' + name)
    return dependencies[name]
  }, exports)
  return exports.default.setup({}, { expose: () => {} })
}
