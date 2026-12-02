# 03 ETA 历史回放评估与校准指标

**所属 Spec** `eta/0001`（链接：`../../docs/specs/eta/0001-in-transit-delivery-estimate.md`）

**状态** `ready-for-agent`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 依赖 `eta-0001/01`；待 `01` 完成后与 `02` 并行或顺序接续。

## 必读范围（精准指针）

- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`（回放设计、校准集与评估指标）
- **数据库 / 架构**：`docs/DATABASE.md`（L182–L187 估时评估记录）、`docs/ARCHITECTURE.md`（L83–L88）

## 业务结果

1. 实现确定性时间点回放评估器：按日期/趟次严格隔离校准集与评估集，预测时点仅可见当时已发生的输入（禁止未来信息泄漏），标签取 MySQL 已提交有效交付事件的实际时间。
2. 同一批预测时点上对比「固定单站耗时基线」与「基础动态 ETA 引擎」，输出并可复算：点预测 MAE、区间覆盖率、区间平均宽度、可出预测比例（availability ratio）与样本量。
3. 未完成、返站及数据缺失样本与正常评估桶单列统计，提供可复跑合成回放测试与评估报告入口/命令。

## 验收场景

- [ ] 使用留出合成历史趟次回放，校准集与评估集按趟次/日期无重叠，且同一组测试输入可重复复算完全一致的 MAE、覆盖率与宽度。
- [ ] 未交付、返站及缺样本记录被单列统计，不污染有效交付 MAE 与覆盖率指标。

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

- **目标与基线**：待 `eta-0001/01` 合入后接续，与 `eta-0001/02` 无文件写冲突（可并排推进）。
- **本轮约束**：禁止使用预测时刻之后的未来事件特征。
- **下一步**：`01` 完成后派发开发并产出阶段 3 量化对比报告。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**（无则显式填“无”；有则写明变更点、原因及对应源码/迁移位置）：
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**（无则显式填“无”；常规避坑与约束优先写 `tickets/STATE.md`，仅跨阶段改表/公开接口/架构契约时同步 `docs/`，未同步禁止合入 `main`）：
