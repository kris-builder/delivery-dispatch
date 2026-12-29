# 06 体验精简 B3：操作员入库与驿站作业贴现实

**所属 Spec** `fulfillment/0001`（入库扫码）与 `pickup-station/0001`（驿站库存/核销/改上门）；工程契约见 `docs/ENGINEERING.md` 入站与驿站接口行。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 B2（`0595f8c`，分支 `refactor/ux-simplify-eta-removal`）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md` 实现决定（清单外运单自动定位批次）；`docs/specs/pickup-station/0001-transfer-and-receiving.md` 实现决定（库存筛选、页签、改上门回显）。
- **工程规范**：`docs/ENGINEERING.md` 入站行（`INBOUND_BATCH_MISMATCH` 自动重试）与驿站行（`phone`/`homeRequested`）。
- **全局约束**：`tickets/STATE.md` 体验精简批次条目（B3 已记录）。

## 业务结果

真实网点操作员收件时不愿先手工挑批次，驿站站长查件常只记得收件人手机尾号。本批让两处作业贴近现场：

- **M6 扫码免选批次（前端，不动后端契约）**：入库扫码命中 `INBOUND_BATCH_MISMATCH`（运单在本网点另一批次应到清单）时，工作台缓存各批次应到运单集合，自动定位对应批次、切换并以原操作键重试，无需手工「切换批次」。定位失败仍回退原有提示与手工切换按钮。后端 `409` 契约不变。
- **M7 驿站双 Tab + 手机尾号搜索**：扫码作业由单一动作下拉改为三页签（上架备货 / 核销自取 / 改上门诉求，`role=tablist`），分拣员仍只见上架。库存查询增「手机尾号」输入；后端 `GET .../inventory` 增可选 `phone` 参数（`recipient_phone LIKE '%尾号'`，1–11 位数字校验，不返回明文手机号）。
- **M9 诉求状态回显**：库存项增 `homeRequested`（是否存在 OPEN 的 `HOME_DELIVERY_REQUESTED` 异常），界面渲染「改上门待跟进」徽标；登记改上门成功提示明确「待网点跟进，当前自取保管与约定不变」。

保留不动：取件码 6 位防爆破、人工核销 `manualVerified`、改上门保持原自取约定/保管/授权、幂等占位与锁序、防枚举 404。

## 验收场景

- [x] 扫到另一批次应到件自动切换批次并重试成功，实收只记一次；定位失败回退手工切换。
- [x] 库存按手机尾号筛选命中（`phone=0101&waybillNo=000A` 返回 1），无匹配尾号返回 0，非法 `phone=abc` 返回 400。
- [x] 登记改上门后库存项 `homeRequested=true`，未登记件为 false；自取约定/保管/授权保持。
- [x] 前端 75/75 + 构建通过；驿站页签与库存搜索接线正确。

## 验收记录

- **Source Branch / Source Commit**：`refactor/ux-simplify-eta-removal` / 见本票所在提交。
- **Changed Files**：后端 `StationPickupController`（inventory +phone）、`StationPickups`（inventory phone 过滤 + `homeRequested` EXISTS 子查询 + InventoryItem 字段）、`StationPickupClosureHttpTests`（手机尾号/非法参数/诉求回显断言）。前端 `InboundBatchPanel.vue`（M6 自动定位 + 缓存）、`PickupStationWorkbench.vue`（页签 + 手机尾号 + 徽标 + 诉求文案）；测试 `batch1-refinement.test.mjs`（新增 M6 自动定位用例）。文档 `ENGINEERING.md`、fulfillment/0001、pickup-station/0001、`STATE.md`。
- **Tests / Test Results**：Java 定向 `StationPickupClosureHttpTests,PickupCodeTtlAndProofTests,IndustryAlignmentTests`（JDK 21 corretto，真实 MySQL Testcontainers）10/10 通过（含新增手机尾号与诉求回显断言）。前端 `node --test tests/*.test.*` 75/75；`npm run build`（vue-tsc + vite）通过。
- **Unverified Items / Blockers**：全量 `mvnw verify` 未跑（STATE 规则，合入后协调者跑）；`pickup-station.e2e.mjs` 未起演示栈复跑。无阻塞。

## Review 发现

- **审查者与基线**：待用户审查（本批为用户亲自验收的精简批次）。
- **有效发现**：待填。
- **复审结论**：待填。

## 交接摘要 (UTF-8)

- **目标与基线**：体验精简 B3，基于 B2（0595f8c）。完成后依次 B4 调度收敛、B5 收件人与文档收尾，每批独立提交可回滚。
- **本轮约束**：M6 仅前端自动定位，不改后端 `409` 契约；手机尾号搜索不返回明文手机号；不动取件码防爆破与改上门保管语义。
- **下一步**：用户审查 B3 → B4（S5 监控独立路由/S7 今日在岗开关/S8 片区规则降级+补分记忆/S9 草案页默认当前时间+最近草案列表/S10 司机兼岗账号收敛）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **M6 实现路径**：原清单「扫码免选批次」未新建后端按运单定位端点（避免扩大范围），改为前端缓存各批次应到清单、命中 mismatch 时自动切换重试。后端 `INBOUND_BATCH_MISMATCH` 语义与契约保持。已据此更新 fulfillment/0001 实现决定（原「提示员工切换批次」改为自动定位）。
- **M7 页签数量**：清单称「双 Tab」，实现为三页签（上架/核销/改上门），把原下拉的三个动作平铺为页签，更清晰且保留分拣员仅上架的权限收敛。
- **需晋升的长期规则**：已写入 STATE 体验精简批次条目（库存 phone/homeRequested、入库自动定位批次）。