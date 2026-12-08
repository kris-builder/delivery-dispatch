// 演示录屏：Playwright 原生录像（headless Edge），三视角各一段 webm，供 README 与面试演示。
// 前置：review/演示栈已起（Java 8080 + Python 18081 + Vite 5173）且已 seed showcase。
// 用法：node scripts/record-demo.mjs   （产物 logs/demo-video/*.webm，再用 ffmpeg 合并/转码）
import { chromium } from '../web/node_modules/playwright/index.mjs'
import { readFileSync, readdirSync, mkdirSync } from 'node:fs'
import { statSync } from 'node:fs'
import path from 'node:path'

const origin = process.env.DEMO_ORIGIN || 'http://127.0.0.1:5173'
const inbox = process.env.DELIVERY_RECIPIENT_INBOX || 'logs/recipient-inbox'
const password = process.env.DEMO_PASSWORD || 'Demo1234!'
const outDir = process.env.DEMO_VIDEO_DIR || 'logs/demo-video'
mkdirSync(outDir, { recursive: true })

const browser = await chromium.launch({ channel: 'msedge', headless: true })
const videos = []
const pause = ms => new Promise(resolve => setTimeout(resolve, ms))

async function scene(name, run) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    recordVideo: { dir: outDir, size: { width: 1440, height: 900 } },
  })
  const tab = await context.newPage()
  tab.setDefaultTimeout(15000)
  try {
    await run(tab)
  } finally {
    const video = tab.video()
    await tab.close()
    await context.close()
    if (video) videos.push({ name, file: await video.path() })
  }
}

const button = (tab, label) => tab.getByRole('button', { name: label, exact: true })
const field = (tab, label) => tab.getByLabel(label, { exact: true })

async function staffLogin(tab, account) {
  await tab.goto(origin)
  await field(tab, '登录名').fill(account)
  await field(tab, '密码').fill(password)
  await button(tab, '登录').click()
  await tab.waitForResponse(r => r.url().endsWith('/employee-auth/login') && r.status() === 200)
}

// 场景 1：PC 调度工作台——状态桶、主表、侧滑详情时间线。
await scene('pc-dispatch', async tab => {
  await staffLogin(tab, 'dispatcher-zhou')
  await pause(1200)
  await button(tab, '运单').click()
  await tab.locator('.board-table tbody tr').first().waitFor()
  await pause(1500)
  await tab.getByRole('button', { name: /派送中/ }).first().click()
  await pause(1200)
  await tab.locator('.board-table tbody tr').first().click()
  await tab.locator('.board-drawer').waitFor()
  await pause(2500)
  await tab.keyboard.press('Escape')
  await pause(600)
  await button(tab, '今日概览').click()
  await pause(1500)
})

// 场景 2：配送员手机壳——今日派送任务。
await scene('courier-phone', async tab => {
  await staffLogin(tab, 'courier-chen')
  await pause(2000)
  await tab.getByText(/今日派送任务/).first().waitFor()
  await pause(2000)
})

// 场景 3：收件人——分组列表、详情 hero、AI 客服流式回答。
await scene('recipient-ai', async tab => {
  await tab.goto(`${origin}/recipient.html`)
  await field(tab, '手机号').fill('+8610000000101')
  await button(tab, '获取验证码').click()
  await tab.waitForResponse(r => r.url().endsWith('/otp-challenges') && r.status() === 202)
  const latest = readdirSync(inbox).filter(f => f.endsWith('.txt'))
    .map(f => path.join(inbox, f))
    .sort((a, b) => statSync(b).mtimeMs - statSync(a).mtimeMs)[0]
  await field(tab, '验证码').fill(readFileSync(latest, 'utf8').trim())
  await button(tab, '登录').click()
  await tab.waitForResponse(r => r.url().endsWith('/recipient-auth/login') && r.status() === 200)
  await pause(1500)
  await tab.getByRole('button', { name: /0002/ }).first().click()
  await pause(2000)
  await button(tab, 'AI 客服').click()
  await tab.getByRole('dialog', { name: 'AI 智能客服' }).waitFor()
  await pause(800)
  await field(tab, '客服输入框').fill('我的包裹现在到哪了？什么时候能送到？')
  await button(tab, '发送').click()
  await pause(4000)
  await tab.locator('.ai-chat .close-btn').click()
  await pause(800)
})

await browser.close()
console.log(JSON.stringify(videos, null, 2))