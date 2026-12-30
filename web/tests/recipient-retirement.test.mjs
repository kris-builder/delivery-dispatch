import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import test from 'node:test'

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')

test('员工入口不再链接收件人页面或提供收件人快捷登录', () => {
  const app = read('../src/App.vue')
  assert.match(app, /员工登录/)
  assert.doesNotMatch(app, /recipient\.html|收件人登录|收件人查件|RECIPIENT/)
  assert.doesNotMatch(read('../src/demoData.ts'), /收件人|recipient/)
  for (const path of ['../recipient.html', '../src/RecipientPage.vue', '../src/recipientApi.ts']) {
    assert.equal(existsSync(new URL(path, import.meta.url)), false, path)
  }
})

test('已退役 URL 不重定向到员工页面，员工运单详情保留追溯和凭证入口', () => {
  assert.match(read('../vite.config.ts'), /appType: 'mpa'/)
  assert.match(read('../nginx.conf'), /try_files \$uri \$uri\/ =404/)
  assert.match(read('../src/StaffParcelDetail.vue'), /<ParcelTracePanel/)
  assert.match(read('../src/DeliveryOutcomePanel.vue'), /查看签收凭证/)
  assert.match(read('../src/deliveryOutcomeApi.ts'), /\/api\/v1\/staff\/parcels\/\$\{parcelId\}\/proof/)
})

test('现场批次分别覆盖丢响重放和普通发布，不依赖收件人登录变量', () => {
  const flow = read('./live-batch.e2e.mjs')
  assert.match(flow, /async function runBatch\(simulateLostResponse\)/)
  assert.match(flow, /if \(simulateLostResponse\) \{[\s\S]*committedId = \(await original\.json\(\)\)\.id[\s\S]*route\.abort\('failed'\)/)
  assert.match(flow, /simulateLostResponse \? '重试本次预报' : '接收新预报（3 票）'/)
  assert.match(flow, /simulateLostResponse \? 200 : 201/)
  assert.match(flow, /if \(simulateLostResponse\) assert\.equal\(batch\.id, committedId\)/)
  assert.match(flow, /assert\.notEqual\(await runBatch\(true\), await runBatch\(false\)\)/)
  assert.doesNotMatch(flow, /if \(login\)|login \?/)
})

test('回库追溯 E2E 只在保管与异常追溯区域检查节点', () => {
  assert.match(read('../src/ParcelTracePanel.vue'), /aria-label="保管与异常追溯"/)
  assert.match(read('./refinement-abc.e2e.mjs'), /getByRole\('region', \{ name: '保管与异常追溯' \}\)\.getByText\('配送员已回交网点', \{ exact: true \}\)/)
})
