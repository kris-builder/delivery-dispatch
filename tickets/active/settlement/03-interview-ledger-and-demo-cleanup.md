# D 真实结算与演示内容清理

**所属 Spec** [fulfillment/0002-exception-ownership-and-recovery.md](../../../docs/specs/fulfillment/0002-exception-ownership-and-recovery.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** C 的统计与筛选口径已定；结算独立接口和组件可先开发。App.vue 接线与真实异常入口在 C 接入后完成。结算沿用现有 Controller 与追加式台账契约。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 D 节为完整验收条件。

## 业务结果

调度可从任意运单核对真实关联流水及冲正。主导航剔除模拟工单和虚构结果，异常使用 C 的真实入口。

## 验收场景

- [ ] 接入 ledger、summary、diffs，按各自查询契约传参；汇总独立于页，保留金额字符串、币种、原流水和独立空态、错误、权限。
- [ ] 真实计提、独立扣减与冲正样例；验证追加、重复审批、网点隔离及至少一笔 API 对库。000726080003 保持张先生、失败待返站起始事实。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**：
- **复审结论**：

## 交接摘要

- 先用当前实现复现，再补针对性回归。以实际运行证据区分内存、真实服务和外部依赖；使用隔离端口与库，不推送、不合并、不调用付费模型。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 协调者确认的只读接线

- `ledger` 支持 `workerId/startDate/endDate/page/pageSize`，`summary` 支持相同业务范围但不含分页，`reconcile/diffs` 独立用 `businessDate/page/pageSize`。
- 从任意运单定位流水需要精确运单过滤。现有 ledger/summary 无此入参，允许增量添加可选 `waybillNo`，复用网点/岗位及精确大小写语义，保持无参数旧契约。数据库完成所有筛选与汇总。
- 对 `000726080003` 禁止用任何金额或签收争议假设填充页面或造数。追加流水及冲正必须用另一个合成样例走已有写接口。
