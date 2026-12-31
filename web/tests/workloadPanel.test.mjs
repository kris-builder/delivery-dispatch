import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'
import * as serverRenderer from 'vue/server-renderer'

const source = file => readFileSync(new URL('../src/' + file, import.meta.url), 'utf8')
const filename = 'WorkloadPanel.vue'
const { descriptor } = parse(source(filename), { filename })
const script = compileScript(descriptor, { id: filename }).content

function load(code, imports = {}) {
  const { outputText } = ts.transpileModule(code, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } })
  const exports = {}
  new Function('require', 'exports', outputText)(name => {
    assert.ok(Object.hasOwn(imports, name), 'unexpected import: ' + name)
    return imports[name]
  }, exports)
  return exports
}

const { ApiError } = load(source('api.ts'))
const stationTime = load(source('stationTime.ts'))
const { code, errors } = compileTemplate({
  source: descriptor.template.content, filename, id: filename, ssr: true, ssrCssVars: [],
})
assert.deepEqual(errors, [])
const { ssrRender } = load(code, { vue, 'vue/server-renderer': serverRenderer })

function setup(requestJson, { team = false } = {}) {
  let dispose
  let activate
  const events = []
  const { default: component } = load(script, {
    vue: { ...vue, onMounted: callback => { activate = callback }, onUnmounted: callback => { dispose = callback } },
    './api': { ApiError, requestJson },
    './stationTime': {
      createStationTime: () => ({ nowInput: () => stationTime.createStationTime().nowInput(new Date('2026-12-31T16:30:00Z')) }),
    },
  })
  const panel = component.setup({ team }, { emit: event => events.push(event), expose: () => {} })
  const render = () => serverRenderer.renderToString(vue.createSSRApp({ setup: () => ({ ...panel, team }), ssrRender }))
  return { panel, render, events, dispose, activate }
}

const row = {
  employeeId: '9007199254740993', employeeName: '王师傅', role: 'NETWORK_COURIER',
  sortCount: 0, deliveredCount: 17, openIssueCount: 2,
}

test('人员作业量使用北京时间业务日，只读查询并区分当前未结异常与每日计件', async () => {
  const calls = []
  const { panel, render, activate } = setup(async (path, options) => {
    calls.push({ path, options })
    return { businessDate: '2027-01-01', items: [row] }
  }, { team: true })
  assert.equal(panel.businessDate.value, '2027-01-01')
  activate()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(calls.length, 1)
  assert.equal(calls[0].path, '/staff/workload?businessDate=2027-01-01')
  assert.deepEqual(Object.keys(calls[0].options), ['signal'], '只走 GET，不提供写入方法')
  const html = await render()
  assert.match(html, /<table>/)
  assert.match(html, /王师傅/)
  assert.match(html, /有效妥投/)
  assert.match(html, /结果更正后按仍有效的记录计数/)
  assert.match(html, /当前未结异常/)
  assert.match(html, /不代表员工过错/)
  assert.match(html, /<td data-workload-sort>0<\/td><td data-workload-delivered>17<\/td><td>2<\/td>/)
  assert.doesNotMatch(html, /派费|对账|货币/)
})

test('手机端本人作业量不使用宽表，切换日期及卸载时中止旧请求', async () => {
  const requests = []
  const { panel, render, dispose } = setup((path, { signal }) => new Promise(resolve => requests.push({ path, signal, resolve })))
  const old = panel.load()
  panel.businessDate.value = '2026-12-30'
  const latest = panel.load()
  assert.equal(requests[0].signal.aborted, true)
  requests[1].resolve({ businessDate: '2026-12-30', items: [row] })
  await latest
  requests[0].resolve({ businessDate: '2027-01-01', items: [] })
  await old
  const html = await render()
  assert.match(html, /<dl class="workload-self"/)
  assert.match(html, /<dd>17<\/dd>/)
  assert.doesNotMatch(html, /<table>|暂无/)
  assert.equal(panel.result.value.businessDate, '2026-12-30')
  const leaving = panel.load()
  dispose()
  assert.equal(requests[2].signal.aborted, true)
  requests[2].resolve({ businessDate: '2026-12-30', items: [row] })
  await leaving
  assert.equal(panel.result.value, null)
})

test('作业量请求保留错误与会话失效信号，不渲染成功的空表', async () => {
  const unavailable = setup(async () => { throw new ApiError('读取失败', 503, null) })
  await unavailable.panel.load()
  assert.match(await unavailable.render(), /role="alert">读取失败/)
  assert.doesNotMatch(await unavailable.render(), /没有可查看的作业记录/)
  const expired = setup(async () => { throw new ApiError('请登录', 401, null) })
  await expired.panel.load()
  assert.deepEqual(expired.events, ['sessionExpired'])
  assert.equal(expired.panel.result.value, null)
})
