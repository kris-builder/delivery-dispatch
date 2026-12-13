import assert from 'node:assert/strict'
import { mkdtemp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { createServer } from 'vite'

const playwright = process.argv[2]
assert.ok(playwright, 'Pass the local Playwright index.mjs path.')
const { chromium } = await import(pathToFileURL(playwright))
const artifacts = await mkdtemp(join(tmpdir(), 'delivery-parcel-trace-'))
const root = fileURLToPath(new URL('../', import.meta.url))
const pagePath = '/__parcel_trace'
const entry = '/__parcel_trace_entry.js'
const server = await createServer({
  root,
  server: { port: 0, strictPort: true, hmr: false },
  plugins: [{
    name: 'parcel-trace-test-page',
    configureServer(vite) {
      vite.middlewares.use(pagePath, (_request, response) => {
        response.setHeader('Content-Type', 'text/html; charset=utf-8')
        response.end(`<!doctype html><html lang="zh-CN">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <div id="app"></div>
          <script type="module" src="${entry}"></script>`)
      })
    },
    resolveId(id) {
      if (id === entry) return id
    },
    load(id) {
      if (id === entry) {
        return `import { createApp, h, ref } from 'vue';
            import Panel from '/src/ParcelTracePanel.vue';
            createApp({ setup() {
              const id = ref('1');
              const expired = ref(0);
              return () => h('main', { style: 'width:min(100%, 360px); min-width:0' }, [
                ...['2', '3', '4', '5'].map(value => h('button', { onClick: () => id.value = value }, value)),
                h('output', { id: 'expired' }, expired.value),
                h(Panel, { parcelId: id.value, onSessionExpired: () => expired.value++ })
              ]);
            }}).mount('#app');`
      }
    },
  }],
})

const worker = { kind: 'WORKER', workerId: '91', workerKind: 'NETWORK_COURIER' }
const network = { kind: 'NETWORK', unitId: '12' }
const at = '2026-12-12T13:20:30+08:00'
const history = {
  currentHolder: worker, authorization: null,
  handovers: [{ eventId: '10', eventType: 'COURIER_PICKED_UP', occurredAt: at, from: network, to: worker }],
  failedAttempts: [{ id: '11', attemptNo: 1, attemptedAt: at, reasonCode: 'RECIPIENT_UNREACHABLE' }],
  exceptions: [{ id: '13', kind: 'REROUTE_REQUEST', status: 'OPEN', discoveredAt: at, handlingUnitId: '12',
    actions: [{ id: '14', actionType: 'WEBHOOK_RECEIVED', actedAt: at }] }],
}
const empty = { currentHolder: network, authorization: null, handovers: [], failedAttempts: [], exceptions: [] }
let browser
try {
  await server.listen(0)
  browser = await chromium.launch({ channel: 'msedge', headless: true, timeout: 15000 })
  const page = await browser.newPage({ viewport: { width: 390, height: 844 } })
  page.setDefaultTimeout(10000)
  await page.addInitScript(() => {
    // Let the delayed response reach the component even after cancellation.
    const fetch = window.fetch
    window.fetch = (url, options) => fetch(url, { ...options, signal: undefined })
  })

  let finishDelayed
  let attempts = 0
  const requestIds = []
  await page.route('**/api/v1/staff/parcels/*/trace', async route => {
    const id = route.request().url().split('/').at(-2)
    requestIds.push(id)
    if (id === '2') {
      await new Promise(resolve => { finishDelayed = resolve })
    }
    if (id === '4' && ++attempts === 1) {
      await route.fulfill({ status: 503, json: { detail: '故障模拟' } })
    } else if (id === '5') {
      await route.fulfill({ status: 401, json: { code: 'SESSION_EXPIRED' } })
    } else {
      await route.fulfill({ json: { parcelId: id, ...(id === '1' || id === '2' ? history : empty) } })
    }
  })

  const { port } = server.httpServer.address()
  await page.goto(`http://127.0.0.1:${port}${pagePath}`)
  const panel = page.getByRole('region', { name: '保管与异常追溯' })
  await panel.getByText('联系不上收件人').waitFor()
  await panel.getByText('收到外部请求').waitFor()
  assert.equal(await panel.locator('time').first().getAttribute('datetime'), at)
  assert.ok(await panel.evaluate(element => element.scrollWidth <= element.clientWidth))
  await panel.screenshot({ path: join(artifacts, 'trace-390.png') })
  await page.setViewportSize({ width: 1366, height: 768 })
  await panel.screenshot({ path: join(artifacts, 'trace-1366.png') })

  const delayedRequest = page.waitForRequest('**/parcels/2/trace')
  await page.getByRole('button', { name: '2', exact: true }).click()
  await delayedRequest
  await panel.getByText('正在读取追溯记录…').waitFor()
  await panel.getByText('联系不上收件人').waitFor({ state: 'hidden' })
  await page.getByRole('button', { name: '3', exact: true }).click()
  await panel.getByText('暂无交接记录').waitFor()
  await panel.getByText('暂无投递失败记录').waitFor()
  await panel.getByText('暂无异常记录').waitFor()
  const delayedResponse = page.waitForResponse('**/parcels/2/trace')
  finishDelayed()
  await (await delayedResponse).finished()
  await panel.getByText('联系不上收件人').waitFor({ state: 'hidden' })

  await page.getByRole('button', { name: '4', exact: true }).click()
  await panel.getByRole('alert').waitFor()
  await panel.getByRole('button', { name: '重试' }).click()
  await panel.getByText('暂无异常记录').waitFor()
  await page.getByRole('button', { name: '5', exact: true }).click()
  await page.locator('#expired').filter({ hasText: /^1$/ }).waitFor()
  assert.deepEqual(requestIds, ['1', '2', '3', '4', '4', '5'])
  console.log(`Edge component checks passed. Simulated response screenshots: ${artifacts}`)
} finally {
  await browser?.close()
  await server.close()
}
