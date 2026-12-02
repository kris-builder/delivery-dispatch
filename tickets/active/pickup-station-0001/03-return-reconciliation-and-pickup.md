# 03 拒收回库、驿站库存备货核销与改上门诉求

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`、`fulfillment/0002`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 依赖 `pickup-station-0001/02`；待 `02` 完成后接续。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`、`docs/specs/fulfillment/0002-exception-ownership-and-recovery.md`
- **数据库 / 工程规范**：`docs/DATABASE.md`（L158–L181）、`docs/ENGINEERING.md`（L104–L171）

## 业务结果

1. **拒收实物带回与网点收回**：现场拒收/错件由司机实际接回或原车带回并留证，网点操作员实际扫码收回后实物保管才转回网点并记录 `returned_event_id`；缺件保持最后可信交接与待查状态，绝不生成虚假回交事件。
2. **驿站库存、备货上架与自取核销**：本站库存直接从 `parcel` 保管与履约状态读取（无独立库存台账）；站长与本站分拣员可对本站已实收自取件上架/标记备好（分拣员严禁验收、拒收或核销）；站长交付取件人后写入 `delivery_result` 与保管交出，支持操作键重放幂等。
3. **改上门诉求登记**：站长登记待取件的改上门诉求与时间交由网点跟进，登记后原自取约定、实物保管与有效授权继续保持不变。

## 验收场景

- [ ] 破损拒收件经司机接回并由网点操作员扫码收回后保管转回网点，司机本趟结清；缺件保留待查异常，无回交事件。
- [ ] 站长/分拣员备货后收件人可查待取状态与站点信息；站长核销自取后更新 `delivery_result` 与保管；分拣员越权核销/验收或乙站操作甲站包裹被拒绝。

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

- **目标与基线**：待 `pickup-station-0001/02` 合入后接续。
- **本轮约束**：备货/核销均写同一履约事件流；禁止绕开网点操作员直接回库。
- **下一步**：`02` 完成后细化接口契约并派发开发。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
