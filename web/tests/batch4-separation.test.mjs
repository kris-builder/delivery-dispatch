import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'
import * as serverRenderer from 'vue/server-renderer'

function evaluate(source, dependencies) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  new Function('exports', 'require', outputText)(exports, path => {
    assert.ok(path in dependencies, `Missing dependency: ${path}`)
    return dependencies[path]
  })
  return exports
}

function loadModule(name, dependencies = {}) {
  return evaluate(readFileSync(new URL(`../src/${name}.ts`, import.meta.url), 'utf8'), dependencies)
}

function templateOf(filename) {
  const source = readFileSync(new URL(`../src/${filename}`, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

function setupPanel(filename, deps, props = {}, emit = () => {}) {
  const source = readFileSync(new URL(`../src/${filename}`, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: filename })
  const { default: component } = evaluate(content, deps)
  return component.setup(props, { emit, expose: () => {} })
}

async function renderTemplate(filename, state, components = {}) {
  const { code, errors } = compileTemplate({
    source: templateOf(filename), filename, id: filename, ssr: true, ssrCssVars: [],
  })
  assert.deepEqual(errors, [])
  const { ssrRender } = evaluate(code, { vue, 'vue/server-renderer': serverRenderer })
  return serverRenderer.renderToString(vue.createSSRApp({ setup: () => ({ ...state }), ssrRender, components }))
}

const api = loadModule('api')
const stationTime = loadModule('stationTime')

test('4.1 调度概览仅留履约进度与待办；监控面板移除物理删凭证与对账按钮，普通模式隐藏演练按钮', async () => {
  const overviewSrc = readFileSync(new URL('../src/DispatchOverviewPanel.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(overviewSrc, /observability|outbox|prometheus|sentinel/i)

  const obsSrc = readFileSync(new URL('../src/ObservabilityPanel.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(obsSrc, /purge-expired|清理过期\/作废签收凭证|runTodayReconcile|reconcile\/run/,
    '日常监控面板不得保留物理删凭证按钮或当日对账按钮')

  const obsPanel = setupPanel('ObservabilityPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api,
    './parcelBoard': {},
    './stationTime': stationTime,
    './toast': { notify() {} },
  }, { showcase: false })
  obsPanel.snapshot.value = {
    business: {
      inboundLastMinute: 0, inboundToday: 3, inboundScanSuccessCount: 3, inboundDuplicateCount: 0,
      inboundErrorCount: 0, inboundScanSuccessRate: 1, pendingAreaCount: 0, deliverySuccessCount: 3,
      deliveryFailureCount: 0, deliveryFailureRate: 0, pendingReturnCount: 2, outboxPendingCount: 0,
      outboxFailedCount: 0, dlqCount: 0, relayPaused: false, faultDemoEnabled: true,
      outboxAvgLagMs: 10, outboxMaxPendingAgeSeconds: 0,
      apiP95Ms: 25, pickupGuardFallbackCount: 0, checkedAt: '2026-12-25T10:00:00+08:00',
    },
    threadPools: [],
    sentinelResources: [],
  }
  const normalHtml = await renderTemplate('ObservabilityPanel.vue', { ...obsPanel, props: { showcase: false } })
  assert.doesNotMatch(normalHtml, /暂停本实例 Outbox 投递|重复投递验幂等/, '普通模式必须隐藏故障演练控制按钮')
  assert.match(normalHtml, /故障演练注入已关闭/)
  assert.match(normalHtml, /未结配送问题数/)
  assert.match(normalHtml, /查看异常待办/)
  assert.doesNotMatch(normalHtml, /查看待返站运单|派费结算|结算差异/)
})
