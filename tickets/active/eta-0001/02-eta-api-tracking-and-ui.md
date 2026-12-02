# 02 ETA 查询接口、收件人追踪集成与前端展示

**所属 Spec** `eta/0001`、`tracking/0001`（链接：`../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 依赖 `eta-0001/01` 合入或同源分支；待 `01` 验收后按当时接口契约开独立 worktree。

## 必读范围（精准指针）

- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`、`docs/specs/tracking/0001-recipient-parcel-tracking.md`
- **工程规范**：`docs/ENGINEERING.md`（L23–L79 通用契约与核心接口、L104–L171 认证授权与防枚举 404）

## 业务结果

1. 网点员工可查询在途运单的预计送达时段、更新时间、`remainingStops` 及可核对依据；已交付或不在有效趟次时展示真实履约状态与实际交接时间。
2. 收件人查件详情复用同一有效 ETA 时段；跨账号或未授权访问严格保持同构 `404 RESOURCE_NOT_FOUND`（`X-Request-Id` 仅放响应头），且**绝不触发该票 ETA 重算或路线查询**。
3. 前端新增 `web/src/EtaPanel.vue` 并在配送员/网点/收件人界面接入（支持路线停靠序调整与实时估时刷新、无估时降级展示）。

## 验收场景

- [ ] 网点员工与本人收件人读到同一最新 `route_version` 的 ETA 时段、更新时间与剩余站数；配送员改序后页面反映新版本估时。
- [ ] 他人收件人或外网点员工请求返回同构 404/403 拒绝，且 `eta_estimate` 表无新增或重算副作用。
- [ ] 已交付运单只展示实际交付时间与去向，不显示过时估时窗口。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：待 `eta-0001/01` 合入后接续。
- **本轮约束**：保持收件人防枚举 404 与 `+08:00` 格式化约定。
- **下一步**：`01` 完成后再细化接口 DTO 并派发开发。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
