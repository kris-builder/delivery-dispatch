import { DEMO_WAYBILL_MAP } from './demoData'

/**
 * 收货偏好「本地演示」存储。
 * 真实偏好下发与分拣端联动接口待后端接入（收件人偏好 → 片区格口规则 → 扫码强提醒）；
 * 当前仅用 localStorage 在收件人端与操作员/分拣员端之间演示联动效果，不代表真实履约约定。
 */
export interface DemoDeliveryPreference {
  mustHome: boolean
  station: boolean
  callFirst: boolean
}

const KEY = 'demo-delivery-preference'
const DEFAULT: DemoDeliveryPreference = { mustHome: true, station: false, callFirst: false }

export function readDemoPreference(): DemoDeliveryPreference {
  try {
    const raw = localStorage.getItem(KEY)
    if (!raw) return { ...DEFAULT }
    const parsed = JSON.parse(raw) as Partial<DemoDeliveryPreference>
    return { mustHome: !!parsed.mustHome, station: !!parsed.station, callFirst: !!parsed.callFirst }
  } catch {
    return { ...DEFAULT }
  }
}

export function writeDemoPreference(preference: DemoDeliveryPreference) {
  try {
    localStorage.setItem(KEY, JSON.stringify(preference))
  } catch {
    /* 隐私模式等场景下忽略写入失败 */
  }
}

/** 演示运单命中偏好时返回强提醒文案；非演示运单返回 null（真实运单以后端下发为准）。 */
export function demoPreferenceReminder(waybillNo: string): string | null {
  if (!waybillNo || !DEMO_WAYBILL_MAP.has(waybillNo)) return null
  const preference = readDemoPreference()
  const parts: string[] = []
  if (preference.mustHome) parts.push('必须送货上门 · 禁止擅自投柜/驿站')
  if (preference.callFirst) parts.push('派前必须电联')
  if (preference.station && !preference.mustHome) parts.push('可放驿站自取')
  return parts.length ? parts.join('；') : null
}