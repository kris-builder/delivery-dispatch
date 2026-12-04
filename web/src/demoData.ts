export const DEMO_PASSWORD = import.meta.env.VITE_DEMO_PASSWORD || 'Demo1234!'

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
    desc: '一键登录查看本人包裹与实时履约时间轴',
    kind: 'recipient',
    phone: '+8610000000101',
    maskedPhone: '100****0101',
  },
]

export interface DemoWaybillMeta {
  waybillNo: string
  recipientName: string
  maskedPhone: string
  address: string
}

export const DEMO_WAYBILLS: DemoWaybillMeta[] = [
  { waybillNo: '000726080001', recipientName: '张先生', maskedPhone: '100****0101', address: '武汉市江岸区解放大道1288号 万科城3栋902室' },
  { waybillNo: '000726080002', recipientName: '张先生', maskedPhone: '100****0101', address: '武汉市江岸区中山大道1515号 天地御江苑2栋1601室' },
  { waybillNo: '000726080003', recipientName: '张先生', maskedPhone: '100****0101', address: '武汉市江岸区解放大道1288号 万科城5栋403室' },
  { waybillNo: '000726080004', recipientName: '李女士', maskedPhone: '100****0102', address: '武汉市江岸区中山大道1515号 天地御江苑6栋1104室' },
  { waybillNo: '000726080005', recipientName: '张先生', maskedPhone: '100****0101', address: '武汉市江岸区解放大道1288号 万科城1栋2201室' },
  { waybillNo: '000726080006', recipientName: '李女士', maskedPhone: '100****0102', address: '武汉市江岸区中山大道1515号 天地御江苑1栋802室' },
  { waybillNo: '000726080007', recipientName: '张先生', maskedPhone: '100****0101', address: '武汉市江岸区解放大道1288号 万科城8栋501室' },
  { waybillNo: '000726080008', recipientName: '李女士', maskedPhone: '100****0102', address: '武汉市江岸区黄浦大街266号 百步亭花园温馨苑4栋301室' },
]

export const DEMO_WAYBILL_MAP = new Map(DEMO_WAYBILLS.map(item => [item.waybillNo, item]))

export type StatusTone = 'blue' | 'orange' | 'red' | 'green'
export type FulfillmentStage = 'IN_STATION' | 'OUT_FOR_DELIVERY' | 'PENDING_STATION_RETURN' | 'AT_PICKUP_STATION' | 'DELIVERED'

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
      return { stage: 'PENDING_STATION_RETURN', label: '失败待返站', tone: 'red' }
    case 'COURIER_PICKED_UP':
      return { stage: 'OUT_FOR_DELIVERY', label: '派送中', tone: 'orange' }
    default:
      return { stage: 'IN_STATION', label: '在站', tone: 'blue' }
  }
}
