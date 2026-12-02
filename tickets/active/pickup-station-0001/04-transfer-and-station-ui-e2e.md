# 04 转运司机/驿站站长工作台前端与 20/18/1/1 端到端验收

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 依赖 `pickup-station-0001/03`；待 `03` 完成后收尾验收。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`（测试决定 L32–L51）、`docs/ROADMAP.md`（阶段 2 验收门槛 L81）
- **工程规范**：`docs/ENGINEERING.md`（L172–L208 自检与真实 MySQL / E2E 要求）

## 业务结果

1. 新增并接入调度分拨页、转运司机工作台（`web/src/TransferDriverWorkbench.vue`）、驿站站长/分拣员工作台（`web/src/PickupStationWorkbench.vue`）及收件人待自取信息联动展示。
2. 在独立 MySQL 8.4 + 前后端真实浏览器环境下跑通 ROADMAP 阶段 2 门槛闭环：实发 20 件、驿站批签 18 件、破损拒收 1 件（司机带回并网点收回）、缺件 1 件（待查无回交），并走通一票备货上架、收件人自取核销及改上门诉求登记。

## 验收场景

- [ ] 真实浏览器端到端跑通 20/18/1/1 分拨对账、回库收回、备货自取核销与改上门诉求全链路，前后端构建与 MySQL 数据状态核对零失败。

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

- **目标与基线**：待 `pickup-station-0001/03` 合入后接续。
- **本轮约束**：先执行种子与前后端同源代理检查，禁止只用 mock 数据宣称通过。
- **下一步**：`03` 完成后统一收尾阶段 2 E2E 验收并归档。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
