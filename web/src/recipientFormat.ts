// 收件人视角的节点人话标题与北京时间格式化（审查轮 R10：从 RecipientPage 抽出的共享口径）
const NODE_TITLES: Record<string, string> = {
  INBOUND_RECEIVED: '包裹到达派送网点',
  COURIER_PICKED_UP: '快递员已取件，正在派送',
  DELIVERY_FAILED: '本次派送未成功',
  DELIVERED_TO_RECIPIENT: '收件人已签收',
  STATION_PICKUP_READY: '驿站已备好，待取件',
  STATION_PICKED_UP: '已在驿站领取',
}

export function nodeTitle(event: { eventType?: string | null; label?: string | null }) {
  return (event.eventType && NODE_TITLES[event.eventType]) || event.label || '暂无可公开的进度'
}

const eventTime = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
})

export function formatBeijingTime(iso: string) {
  return `${eventTime.format(new Date(iso))} (+08:00)`
}