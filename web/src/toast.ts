export type ToastKind = 'success' | 'error' | 'warning' | 'info'

export interface ToastDetail {
  message: string
  kind: ToastKind
}

/** 统一的操作结果提示事件；面板内亦可直接派发同名事件以免新增依赖。 */
export const TOAST_EVENT = 'app-toast'

export function notify(message: string, kind: ToastKind = 'success') {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<ToastDetail>(TOAST_EVENT, { detail: { message, kind } }))
}
