# 01 驿站/司机资料与分拨发布闭环

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`、`station/0001`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`、`../../docs/specs/transfer-driver/0001-station-transfer-workbench.md`）

**状态** `in-progress`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 基线 `main`；工作树分支 `codex/pickup-station-01-dispatch`（**严格预占 Flyway `V19`，严禁占用 `V18` 或触碰 `eta`/`trip_stop` 表**）

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`（L1–L58）、`docs/specs/transfer-driver/0001-station-transfer-workbench.md`（L1–L47）
- **工程规范**：`docs/ENGINEERING.md`（L23–L79 接口契约、L104–L171 认证权限、L172–L208 自检）
- **数据库 / 架构**：`docs/DATABASE.md`（L110–L175 网点/驿站/分拨/异常表结构、L188–L202 落库要点）；对照现有迁移 `V1..V17_1` 核实已建列后再写 `V19`

## 业务结果

1. **Flyway `V19__pickup_station_transfer.sql`**（严格用 `V19`，先检查 `V1..V17_1` 避免重复 DDL）：
   - 补齐 `parcel.holder_point_id` 及 `delivery_result` 点位字段（`actual_point_id`、`point_name_snapshot`、`pickup_reference`、`supersedes_result_id` 等，按缺漏补齐）。
   - 扩展 `parcel_authorization` 以兼容驿站分拨授权（例如补齐 `target_unit_id`、`transfer_item_id`，放宽直派专用 `shift_id`/`release_id`/`valid_until` 非空约束或按类型检查约束，保持直派现有行为完全兼容）。
   - 创建 `transfer_batch`（`UQ(network_id, batch_no)`）、`transfer_item`（`UQ(batch_id, parcel_id)`）、`transfer_check`、`parcel_exception`、`exception_action`。
2. **网点下属驿站与转运司机名册维护**（承接 `station/0001` 第 2 阶段候选能力）：
   - 网点调度可登记与查询本网点下属驿站（校验 `org_unit.kind` / `parent_id` 与对应 `pickup_point` 归属），拒绝跨网点或已归属其他网点的驿站。
   - 网点调度可登记与查询本网点转运司机（`worker_profile.kind = 'TRANSFER_DRIVER'`）候选名册，排除普通配送员、停用人员与外网点司机。
3. **分拨批次发布（Dispatcher Transfer Dispatch）**：
   - 按包裹当前有效的 `delivery_agreement` 分流：仅已确认交由本网点下属驿站自取的包裹可进入分拨批次；已确认上门（`HOME`）的包裹留在直派队列不得误入分拨；处于隔离待核（`inbound_quarantine` `UPSTREAM_REVIEW`）或已有冲突有效授权的包裹阻断发布。
   - 发布写入 `transfer_batch`、`transfer_item`、`parcel_authorization`（单包裹同阶段仅一个有效授权）及 `parcel_event`，**发布后包裹实物保管仍留在原网点**（不改变 `parcel.holder_unit_id`）。
   - 使用 `operation_receipt`（`ON DUPLICATE KEY UPDATE` + `FOR UPDATE` + SHA-256 `request_hash`）保证发布幂等与并发安全；严格校验网点调度岗位与同网点边界。

## 验收场景

- [ ] **分流与保管边界**：1 票确认上门 + 2 票确认甲驿站自取时，上门件仅留直派候选，2 票自取件成功发布至甲驿站分拨批次与指定本网点 `TRANSFER_DRIVER`；发布后数据库中 2 票保管仍在网点，仅建立授权。
- [ ] **权限与隔离校验**：外网点调度、驿站站长/配送员调用发布或登记外网点驿站/司机时拒绝，且数据库原状态不变；处于 `inbound_quarantine` 的件或非活跃/非本网点司机被阻断。
- [ ] **幂等与并发锁序**：相同 `operation_key` 重试发布返回原结果不重复建批；相同 `operation_key` 不同请求体被拒绝；双发布竞争同一包裹在真实 MySQL 下不部分写入且不死锁。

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

- **目标与基线**：从 `main` 起独立 worktree `codex/pickup-station-01-dispatch`，落地 `V19__pickup_station_transfer.sql`、下属驿站/转运司机名册及分拨发布服务与 HTTP API。
- **本轮约束**：绝不占 `V18`；绝不破坏现有 MVP 直派计划发布与 `parcel_authorization` 已有测试；测试输出重定向到 `logs/*.log`。
- **下一步**：完成编码、全量回归与真实 MySQL 验证后更新本票并等待独立 Review。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
