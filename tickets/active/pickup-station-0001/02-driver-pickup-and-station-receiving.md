# 02 实发装车、司机接手与驿站到站批签/差异登记

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 依赖 `pickup-station-0001/01` 合入或接续其分支；待 `01` 完成后开独立 worktree。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`、`docs/specs/transfer-driver/0001-station-transfer-workbench.md`
- **数据库 / 工程规范**：`docs/DATABASE.md`（L158–L181）、`docs/ENGINEERING.md`（L104–L171）

## 业务结果

1. **装车实发与司机接手**：网点操作员与指定 `TRANSFER_DRIVER` 核对实物并确认装车接手（未装车保留待发，隔离待核异常件禁止装车），记录 `sent_event_id` 与交接保管变更。
2. **到站核对与原子批签**：司机查看本人有效指派批次实发清单；目标驿站站长与司机当面核对后，一次提交批量签收正常件（原子追加逐票 `received_event_id` 与交接事件，保管转入驿站）。
3. **现场差异与已批准破损件核对**：对破损、缺件、错件（含无应收条目的现场错件）逐票登记 `transfer_check` 与 `parcel_exception`；经收件人同意继续配送的外包装破损件按既有留证逐票核对接收并保留当面验收标记；严格校验司机账号绑定档案、所属驿站与幂等重放。

## 验收场景

- [ ] 20 件实发到站后，站长一次批签 18 件正常件、逐票登记 1 件破损拒收与 1 件缺失，仅 18 件转入驿站保管，拒收与缺件均不进入驿站正常库存。
- [ ] 非本人司机、已被替换司机、外驿站站长或驿站分拣员尝试验收/接手均被拒绝；同一操作键重复签收返回原结果且不重复记账。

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

- **目标与基线**：待 `pickup-station-0001/01` 合入后接续。
- **本轮约束**：严格沿用锁序与 `operation_receipt` 幂等占位；错件/缺件不得误造伪回收事件。
- **下一步**：`01` 完成后细化装车与验收 DTO 契约并派发开发。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
