# 06 体验精简 B2：配送员工作台贴现实

**所属 Spec** `courier/0001`（链接：`../../../docs/specs/courier/0001-trip-delivery-workbench.md`）；工程契约见 `docs/ENGINEERING.md` 配送接口目录与批量写入口段。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 B1（`e9c19ec`，分支 `refactor/ux-simplify-eta-removal`）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/courier/0001-trip-delivery-workbench.md` 用户故事 6/7、实现决定（失败原因、电话、查证措辞、回库复扫）与验收场景。
- **工程规范**：`docs/ENGINEERING.md` 配送接口目录「当前趟次」行（`recipientPhone` 仅实持件）与批量写入口段（6 个 `reasonCode`）。
- **全局约束**：`tickets/STATE.md` 体验精简批次条目（B2 已记录）。

## 业务结果

真实末端配送员在手机上单手作业，界面不应暴露分布式工程术语，也不应要求逐票先选签收类型再点确认。本批让工作台贴近现场：

- **失败原因补全（M2/M3）**：`RECIPIENT_UNREACHABLE`/`ACCESS_BLOCKED` 之外增 `RECIPIENT_REFUSED`（拒收）、`WRONG_PHONE`（电话错误）、`WRONG_ADDRESS`（地址错误）、`RECIPIENT_REQUESTED_STATION`（收件人口头要求驿站自取）。后端 `CourierDelivery.FAILURE_REASONS` 与 `ParcelTrace.failures()` 白名单、前端两处原因下拉与轨迹标签同步。口头要求自取**复用现有 fail→返站→网点备货自取链路**，诉求随 `delivery_attempt.reason_code` 与事件留痕，不新建途中改投流程。
- **一键拨号（M1）**：当前趟次中本人**实际在持**件附 `recipientPhone`（`CourierPickups.TripParcelItem` 增字段，active 查询取 `p.recipient_phone`，processed 传 null），工作台渲染 `tel:` 链接。候领清单与已处理件不返回电话。
- **签收一键化（M4）**：主按钮默认「确认送达」（本人签收），选代收后显示「确认代收」；签收类型与凭证上传收进默认折叠的「代收或加凭证」。保留「登记投递失败」「已交回，明日再派」。
- **术语白话化（S3）+ 自动重试（S4）**：「查证回执/原键重试/原操作标识」改为「确认结果/重试」，界面不再展示操作键；查证遇网络抖动自动重试一次（同键幂等），登记投递遇网络抖动同键自动重试一次再落待确认。401/404/其他 ApiError 行为不变。
- **回库降级措辞（S6）**：「装车回库模式·复扫恢复未出库」→「回库复扫·扫已领件恢复未出库」，「进入回库模式」→「回库复扫」（机制保留）。
- **删候领授权版本展示**：候领清单不再显示「授权版本 N」，「有效期至」→「可领至」；「有效投递尝试 N 次」→「已尝试 N 次」。

保留不动：后端幂等/锁序/Outbox/账本、领件授权校验、回库 `tripParcelId`/`receivedEventId` 防误退、留仓次日派、自动收尾。

## 验收场景

- [x] 6 个失败原因码均可登记（200），`INVALID_REASON` 仍 400；DB `reason_code` 落库正确。
- [x] 当前趟次本人实持件暴露 `recipientPhone`，候领/已处理件不暴露。
- [x] 签收默认本人一键确认；选代收携带 `signType`；凭证可选上传。
- [x] 查证/重试文案白话化，网络抖动自动重试一次；404 未命中仍落待确认。
- [x] 前端 74/74 + 构建通过；e2e 断言同步（确认送达/已尝试/折叠代收/.outcome-panel）。

## 验收记录

- **Source Branch / Source Commit**：`refactor/ux-simplify-eta-removal` / 见本票所在提交。
- **Changed Files**：19 项。后端 `CourierDelivery`（6 码）、`ParcelTrace`（白名单）、`CourierPickups`（TripParcelItem +recipientPhone）、`CourierPickupQueries`（active 取电话、processed null）、`CourierTripClosureHttpTests`（新增 `acceptsExpandedFailureReasonsAndExposesRecipientPhoneForHeldParcels`）。前端 `CourierWorkbenchPanel.vue`（术语/折叠签收/拨号/回库措辞/删授权版本/自动重试）、`courierWorkbenchHelpers.ts`（接口+查证自动重试+前缀文案）、`courierDeliveryApi.ts`/`batchScanApi.ts`（6 原因）、`ParcelTracePanel.vue`（+4 标签）；测试 `courierWorkbench`/`batch6-ux-helpers`/`workbenchEntries`/`live-batch.e2e`/`refinement-abc.e2e`/`station-return.e2e`。文档 `ENGINEERING.md`、courier Spec、`STATE.md`。
- **Tests / Test Results**：Java 定向 `CourierTripClosureHttpTests,CourierLoadReturnHttpTests,ParcelTraceHttpTests,IndustryAlignmentTests`（JDK 21 corretto，真实 MySQL Testcontainers）：`CourierTripClosureHttpTests` 16/16（含新用例；首轮回库件电话 UPDATE 时序与 fail 返回 200 两处修正后通过），其余 3 类首轮通过。前端 `node --test tests/*.test.*` 74/74；`npm run build`（vue-tsc + vite）通过。
- **Unverified Items / Blockers**：全量 `mvnw verify` 未跑（STATE 规则，合入后协调者跑）；`live-batch`/`refinement-abc`/`station-return` e2e 已同步断言但未起演示栈复跑。无阻塞。

## Review 发现

- **审查者与基线**：待用户审查（本批为用户亲自验收的精简批次）。
- **有效发现**：待填。
- **复审结论**：待填。

## 交接摘要 (UTF-8)

- **目标与基线**：体验精简 B2，基于 B1（e9c19ec）。完成后依次 B3 操作员/驿站、B4 调度、B5 收件人与文档收尾，每批独立提交可回滚。
- **本轮约束**：不动后端幂等/锁序/Outbox/账本；M5 自动授权单独留票；历史 Flyway 迁移不改。
- **下一步**：用户审查 B2 → B3（M6 扫码免选批次/M7 双 Tab+手机尾号搜索/M9 诉求状态回显）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **M3 收敛为原因码（执行偏差）**：原清单 M3 为「现场口头同意改投」。核查代码：配送员投递仅支持 HOME（`record()` 要求 HOME active agreement），全仓无 LOCKER/SHOP/备用点途中改投流程，`delivery_agreement` 的 PICKUP 仅演示种子写入。新建改投流程会扩大业务范围，违背用户「不扩大范围、精简」原则。故收敛为新增 `RECIPIENT_REQUESTED_STATION` 失败原因码，复用现有 fail→返站→备货自取链路，口头诉求随原因码与事件留痕。已据此修正 courier Spec 中原本超前描述「改投同意才可交驿站/快递柜」的实现决定与 3 条验收场景（改为失败→返站→网点备货自取的真实路径）。
- **顺带清理 B1 遗留**：courier Spec 实现决定中「使旧 ETA 失效」句已删（ETA 随 V36 移除）；`refinement-abc.e2e.mjs`/`live-batch.e2e.mjs` 中 `.eta-panel` 选择器改为 `.outcome-panel`（B1 漏网的 e2e 引用）。
- **需晋升的长期规则**：已写入 STATE 体验精简批次条目（6 失败码、电话仅实持件、口头自取复用返站链路）。