export interface ScanRejection {
  clientEventId: string
  code: string
  message: string
}

export const failureReasons = [
  { value: 'RECIPIENT_UNREACHABLE', label: '联系不上收件人' },
  { value: 'ACCESS_BLOCKED', label: '无法进入小区或楼栋' },
] as const

export function beijingScanTime(now = new Date()): string {
  return new Date(now.getTime() + 8 * 60 * 60 * 1000).toISOString().replace('Z', '+08:00')
}
