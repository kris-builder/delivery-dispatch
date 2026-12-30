export interface DemoRole {
  id: 'dispatcher' | 'courier' | 'operator' | 'recipient'
  name: string
  badge: string
  desc: string
  kind: 'employee' | 'recipient'
  loginName?: string
  phone?: string
  maskedPhone?: string
}

export const DEMO_ROLES: DemoRole[] = [
  {
    id: 'dispatcher',
    name: '江岸调度员',
    badge: '桌面后台',
    desc: '查看网点指标、排班、生成并发布配送草案',
    kind: 'employee',
    loginName: 'dispatcher-zhou',
  },
  {
    id: 'courier',
    name: '配送员-小陈',
    badge: '手机端',
    desc: '模拟扫码领件、上门妥投与失败返站登记',
    kind: 'employee',
    loginName: 'courier-chen',
  },
  {
    id: 'operator',
    name: '网点操作员',
    badge: '手机端',
    desc: '手机扫码分拣、大字格口指引与异常隔离登记',
    kind: 'employee',
    loginName: 'operator-xu',
  },
  {
    id: 'recipient',
    name: '收件人-张先生',
    badge: '手机端',
    desc: '一键登录查看本人包裹与实时物流详情',
    kind: 'recipient',
    phone: '+8610000000101',
    maskedPhone: '100****0101',
  },
]

export type StatusTone = 'blue' | 'orange' | 'red' | 'green'
export type FulfillmentStage = 'IN_STATION' | 'OUT_FOR_DELIVERY' | 'PENDING_STATION_RETURN' | 'STATION_RETURNED' | 'AT_PICKUP_STATION' | 'DELIVERED'

export interface StatusBadgeMeta {
  stage: FulfillmentStage
  label: string
  tone: StatusTone
}

export function classifyFromEventType(eventType: string | null | undefined): StatusBadgeMeta {
  switch (eventType) {
    case 'STATION_PICKUP_READY':
      return { stage: 'AT_PICKUP_STATION', label: '待取件', tone: 'blue' }
    case 'STATION_PICKED_UP':
      return { stage: 'DELIVERED', label: '已领取', tone: 'green' }
    case 'DELIVERED_TO_RECIPIENT':
      return { stage: 'DELIVERED', label: '已签收', tone: 'green' }
    case 'DELIVERY_FAILED':
      // 受阻仍由配送员持有（任务书 15C/104），不显示已返站。
      return { stage: 'OUT_FOR_DELIVERY', label: '派送异常', tone: 'red' }
    case 'COURIER_LOAD_RETURNED':
      return { stage: 'IN_STATION', label: '已回库', tone: 'blue' }
    case 'STATION_RETURN_RECEIVED':
      return { stage: 'STATION_RETURNED', label: '网点已收回', tone: 'blue' }
    case 'COURIER_PICKED_UP':
      return { stage: 'OUT_FOR_DELIVERY', label: '派送中', tone: 'orange' }
    default:
      return { stage: 'IN_STATION', label: '运输中', tone: 'blue' }
  }
}
