# C 调度与运单统一事实查询

**所属 Spec** [fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md](../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** A、B 完成后启动第二批，C 先于改 App.vue 的 D。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 C 节为完整验收条件。

## 业务结果

当前待办按网点所有有效在途及待处理实物状态聚合，跨日未完成继续计入。今日发生量按北京时间 [00:00, 次日 00:00) 的有效实收、实际交付事件去重计票。移除无同一批分母的签收率。统计与列表同一状态判定及筛选语义。

## 验收场景

- [ ] 服务端聚合并返回口径、时间和下钻查询；保留原 status，实现待返站、已收回、驿站已接收、已备好与未知状态区分。
- [ ] 如保留 24 小时未更新，以已提交履约事件的最近业务时间定义，排除终态并独立标识；首页只链接实际支持的筛选。
- [ ] 验证两网点、多批和多页、跨日、空数据、失败及静态数据卡片等于 total；保留请求数、执行计划和截图。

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
