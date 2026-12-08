import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import ParcelBoardPanel from '../../src/ParcelBoardPanel.vue'

interface Call { url: string; init?: RequestInit }

const outParcel = {
  parcelId: 'p-1',
  waybillNo: '000726080002',
  status: 'RECEIVED',
  firstReceivedAt: '2026-12-08T09:00:00+08:00',
  receivedBatch: null,
  area: { id: 'a-1', name: '江汉片区' },
  pendingAreaReason: null,
  expectedBatches: [],
  recipientName: '张先生',
  maskedPhone: '138****0101',
  address: '武汉市江汉区演示路 1 号',
  events: [
    { type: 'INBOUND_RECEIVED', occurredAt: '2026-12-08T09:00:00+08:00', actorName: '徐操作', actorRole: 'NETWORK_OPERATOR' },
    { type: 'COURIER_PICKED_UP', occurredAt: '2026-12-08T10:00:00+08:00', actorName: '陈配送', actorRole: 'NETWORK_COURIER' },
  ],
  estimate: null,
}
const deliveredParcel = {
  ...outParcel,
  parcelId: 'p-2',
  waybillNo: '000726080001',
  events: [
    { type: 'INBOUND_RECEIVED', occurredAt: '2026-12-07T09:00:00+08:00' },
    { type: 'DELIVERED_TO_RECIPIENT', occurredAt: '2026-12-07T18:00:00+08:00' },
  ],
}

let calls: Call[] = []
let status = 200

function pageResponse(items: unknown[]) {
  return { items, total: items.length, page: 1, pageSize: 20 }
}

beforeEach(() => {
  calls = []
  status = 200
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    calls.push({ url, init })
    if (status !== 200) {
      return new Response(JSON.stringify({ detail: '会话已过期', code: 'SESSION_EXPIRED' }), {
        status, headers: { 'Content-Type': 'application/problem+json' },
      })
    }
    if (url.includes('/estimates')) {
      return Response.json({ items: {} })
    }
    return Response.json(pageResponse([outParcel, deliveredParcel]))
  }))
})

afterEach(() => {
  vi.unstubAllGlobals()
})

async function mounted() {
  const wrapper = mount(ParcelBoardPanel, { attachTo: document.body })
  await flushPromises()
  return wrapper
}

describe('ParcelBoardPanel 行为', () => {
  it('读取列表后渲染主表行与状态徽章', async () => {
    const wrapper = await mounted()
    const rows = wrapper.findAll('.board-table tbody tr')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('000726080002')
    expect(rows[0].text()).toContain('派送中')
    expect(rows[1].text()).toContain('已签收')
    expect(wrapper.find('.board-count').text()).toContain('共 2 票')
    wrapper.unmount()
  })

  it('点击行打开侧滑详情并渲染倒序时间线，关闭后移除', async () => {
    const wrapper = await mounted()
    await wrapper.findAll('.board-table tbody tr')[0].trigger('click')
    await flushPromises()
    const drawer = wrapper.find('.board-drawer')
    expect(drawer.exists()).toBe(true)
    expect(drawer.attributes('role')).toBe('dialog')
    const titles = drawer.findAll('.v-head strong').map(node => node.text())
    expect(titles[0]).toBe('快递员已取件，正在派送')
    expect(titles[1]).toBe('包裹到达派送网点')
    expect(drawer.text()).toContain('操作员 徐操作')
    await drawer.find('button[aria-label="关闭详情"]').trigger('click')
    expect(wrapper.find('.board-drawer').exists()).toBe(false)
    wrapper.unmount()
  })

  it('切换状态桶会带 status 参数重新请求', async () => {
    const wrapper = await mounted()
    const bucketButton = wrapper.findAll('.board-buckets button')
      .find(button => button.text() === '待取件')
    await bucketButton!.trigger('click')
    await flushPromises()
    expect(calls.some(call => call.url.includes('/staff/parcels?') && call.url.includes('status=AWAITING_PICKUP'))).toBe(true)
    expect(bucketButton!.attributes('aria-current')).toBe('true')
    wrapper.unmount()
  })

  it('搜索提交把关键词交给后端而不是前端过滤', async () => {
    const wrapper = await mounted()
    await wrapper.find('input[type="search"]').setValue('张先生')
    await wrapper.find('.board-toolbar').trigger('submit')
    await flushPromises()
    expect(calls.some(call => call.url.includes('/staff/parcels?') && call.url.includes('q=%E5%BC%A0%E5%85%88%E7%94%9F'))).toBe(true)
    wrapper.unmount()
  })

  it('排序按钮翻转当前页顺序并更新 aria-sort', async () => {
    const wrapper = await mounted()
    expect(wrapper.findAll('.board-table tbody tr')[0].text()).toContain('000726080002')
    await wrapper.find('.th-sort').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('.board-table tbody tr')[0].text()).toContain('000726080001')
    expect(wrapper.find('th[aria-sort]').attributes('aria-sort')).toBe('ascending')
    wrapper.unmount()
  })

  it('401 时向父壳抛出 session-expired 并清空主表，由壳负责跳登录', async () => {
    status = 401
    const wrapper = await mounted()
    expect(wrapper.emitted('session-expired')).toBeTruthy()
    expect(wrapper.findAll('.board-table tbody tr')).toHaveLength(0)
    wrapper.unmount()
  })
})