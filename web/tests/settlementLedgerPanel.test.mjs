import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'

class ApiError extends Error {
  constructor(message, status) {
    super(message)
    this.status = status
  }
}
const money = '9999999999.99'
const reversal = {
  id: '9007199254740993',
  refLedgerId: '9007199254740992',
  waybillNo: '00Ab',
  accountId: '7',
  businessDate: '2026-12-11',
  bizType: 'APPEAL_REVERSAL',
  amount: money,
  currency: 'CNY',
}

test('台账筛选和分页使用真实查询契约，原流水 ID 和金额保持精确', async () => {
  const calls = []
  const view = mount(async (path) => {
    const url = new URL(path, 'http://localhost')
    calls.push(url.pathname + url.search)
    if (url.pathname.endsWith('/ledger')) {
      return { items: [reversal], page: Number(url.searchParams.get('page')), pageSize: 20, total: 21 }
    }
    if (url.pathname.endsWith('/summary')) {
      return { netAmount: money, currency: 'CNY', totals: [{ bizType: 'APPEAL_REVERSAL', amount: money, entries: 21 }] }
    }
    if (url.searchParams.has('businessDate')) {
      return {
        items: [{ id: '8', waybillNo: '00ab', accountId: '7', businessDate: '2026-12-09',
          diffType: 'MISSING_DELIVERY_FEE', expectedAmount: '1.50', actualAmount: '0.00',
          currency: 'CNY', status: 'COMPENSATED', compensatedLedgerId: '9007199254740994' }],
        page: 1, pageSize: 20, total: 1,
      }
    }
    return { items: [], page: 1, pageSize: 20, total: 0 }
  })
  await render()
  assert.match(view.text(), /申诉冲正 · 21 笔/)
  assert.match(view.text(), /9999999999\.99 CNY/)
  const audit = view.all('details').find(node => node.props.class === 'audit-record')
  assert.ok(audit, '核对记录必须保留在可展开详情内')
  assert.notEqual(audit.props.open, true, '默认折叠技术编号')
  assert.equal(flatten(audit).includes('流水编号：9007199254740993'), true)
  assert.equal(flatten(audit).includes('原流水：9007199254740992'), true)
  assert.match(view.text(), /所查业务日期暂无对账差异/)

  const [waybill, worker, start, end, businessDate] = view.all('input')
  waybill.props['onUpdate:modelValue']('00Ab')
  worker.props['onUpdate:modelValue']('7')
  start.props['onUpdate:modelValue']('2026-12-10')
  end.props['onUpdate:modelValue']('2026-12-11')
  view.all('form')[0].props.onSubmit({ preventDefault() {} })
  await render()
  const scope = 'waybillNo=00Ab&workerId=7&startDate=2026-12-10&endDate=2026-12-11'
  assert.deepEqual(calls.slice(3), [
    '/staff/settlement/ledger?' + scope + '&page=1&pageSize=20',
    '/staff/settlement/summary?' + scope,
  ])

  view.all('button').find(button => flatten(button) === '下一页').props.onClick()
  await render()
  assert.equal(calls.length, 6)
  assert.equal(calls.at(-1), '/staff/settlement/ledger?' + scope + '&page=2&pageSize=20')
  assert.match(view.text(), /第 2 页 · 共 21 笔/)

  businessDate.props['onUpdate:modelValue']('2026-12-09')
  view.all('form')[1].props.onSubmit({ preventDefault() {} })
  await render()
  assert.equal(calls.length, 7)
  assert.equal(calls.at(-1), '/staff/settlement/reconcile/diffs?businessDate=2026-12-09&page=1&pageSize=20')
  assert.match(view.text(), /缺少派费流水1\.50 CNY0\.00 CNY已补记查看9007199254740994/)
  view.app.unmount()
})

test('运单作用域切换丢弃迟到响应，各请求独立展示空态、失败和会话失效', async () => {
  const calls = []
  let finishOldLedger
  let expired = 0
  const props = vue.reactive({ waybillNo: '00Ab' })
  const view = mount((path, { signal }) => {
    calls.push({ path, signal })
    if (path.includes('waybillNo=00Ab') && path.includes('/ledger?')) {
      return new Promise(resolve => { finishOldLedger = resolve })
    }
    if (path.includes('waybillNo=00ab')) {
      if (path.includes('/summary?')) return Promise.reject(new ApiError('禁止访问', 403))
      return Promise.resolve({ items: [], page: 1, pageSize: 20, total: 0 })
    }
    return Promise.reject(path.includes('/summary?') ? new Error('offline') : new ApiError('登录超时', 401))
  }, () => ({ ...props, onSessionExpired: () => expired++ }))
  assert.match(view.text(), /加载中/)
  props.waybillNo = '00ab'
  await render()
  assert.equal(calls.find(call => call.path.includes('00Ab') && call.path.includes('/ledger?')).signal.aborted, true)
  finishOldLedger({ items: [reversal], page: 1, pageSize: 20, total: 1 })
  await render()
  assert.match(view.text(), /筛选范围内暂无派费流水/)
  assert.match(view.text(), /当前账号无权查看/)
  assert.doesNotMatch(view.text(), /9007199254740993|对账差异/)

  props.waybillNo = '00Ac'
  await render()
  assert.match(view.text(), /加载失败，请重试/)
  assert.match(view.text(), /登录已失效，请重新登录/)
  assert.equal(expired, 1)
  view.app.unmount()
})

const source = (file) => readFileSync(new URL('../src/' + file, import.meta.url), 'utf8')
const filename = 'SettlementLedgerPanel.vue'
const { descriptor } = parse(source(filename), { filename })
const script = compileScript(descriptor, { id: 'settlement-ledger', inlineTemplate: true }).content

function load(code, imports) {
  const { outputText } = ts.transpileModule(code, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const exports = {}
  new Function('require', 'exports', outputText)(name => {
    assert.ok(Object.hasOwn(imports, name), 'unexpected import: ' + name)
    return imports[name]
  }, exports)
  return exports
}

function mount(requestJson, props = () => ({}), postJson = async () => ({})) {
  const api = { ApiError, requestJson, postJson }
  const component = load(script, {
    vue: { ...vue, vModelText: {} },
    './api': api,
    './settlementApi': load(source('settlementApi.ts'), { './api': api }),
  }).default
  const makeNode = (tag, text = '') => ({ tag, text, props: {}, children: [], parent: null })
  const root = makeNode('root')
  const remove = (node) => {
    node.parent.children.splice(node.parent.children.indexOf(node), 1)
    node.parent = null
  }
  const renderer = vue.createRenderer({
    createElement: makeNode,
    createText: text => makeNode('#text', text),
    createComment: () => makeNode('#comment'),
    setText: (node, text) => { node.text = text },
    setElementText: (node, text) => { node.text = text; node.children = [] },
    patchProp: (node, key, _old, value) => { node.props[key] = value },
    insert(node, parent, anchor) {
      if (node.parent) remove(node)
      parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, node)
      node.parent = parent
    },
    remove,
    parentNode: node => node.parent,
    nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
  })
  const app = renderer.createApp({ render: () => vue.h(component, props()) })
  app.mount(root)
  return { app, text: () => flatten(root), all: (tag) => descendants(root).filter(node => node.tag === tag) }
}

function descendants(node) {
  return [node, ...node.children.flatMap(descendants)]
}

function flatten(node) {
  return descendants(node).map(item => item.text || '').join('')
}

async function render() {
  await new Promise(resolve => setImmediate(resolve))
}
