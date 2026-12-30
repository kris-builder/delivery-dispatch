export interface DemoRole {
  id: 'dispatcher' | 'courier' | 'operator'
  name: string
  badge: string
  desc: string
  loginName: string
}

export const DEMO_ROLES: DemoRole[] = [
  {
    id: 'dispatcher',
    name: '江岸调度员',
    badge: '桌面后台',
    desc: '查看配送进度、安排替班和改派运单',
    loginName: 'dispatcher-zhou',
  },
  {
    id: 'courier',
    name: '配送员-小陈',
    badge: '手机端',
    desc: '扫码领件、上门签收、登记受阻和扫码回库',
    loginName: 'courier-chen',
  },
  {
    id: 'operator',
    name: '网点操作员',
    badge: '手机端',
    desc: '手机扫码分拣、大字格口指引与异常隔离登记',
    loginName: 'operator-xu',
  },
]
