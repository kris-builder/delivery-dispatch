export interface ScanRejection {
  clientEventId: string
  code: string
  message: string
}

export const failureReasons = [
  { value: 'RECIPIENT_UNREACHABLE', label: '联系不上收件人' },
  { value: 'ACCESS_BLOCKED', label: '无法进入小区或楼栋' },
  { value: 'RECIPIENT_REFUSED', label: '收件人拒收' },
  { value: 'WRONG_PHONE', label: '电话错误，无法联系' },
  { value: 'WRONG_ADDRESS', label: '地址错误，无法投递' },
  { value: 'RECIPIENT_REQUESTED_STATION', label: '收件人口头要求驿站自取' },
] as const

export function beijingScanTime(now = new Date()): string {
  return new Date(now.getTime() + 8 * 60 * 60 * 1000).toISOString().replace('Z', '+08:00')
}
