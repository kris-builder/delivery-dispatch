# 02 实发装车、司机接手与驿站到站批签/差异登记

**所属 Spec** [驿站分拨与对账](../../../docs/specs/pickup-station/0001-transfer-and-receiving.md) · [转运司机工作台](../../../docs/specs/transfer-driver/0001-station-transfer-workbench.md)

**状态** `merged`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 在 `codex/pickup-station-02-receiving` 独立工作树接续 PS-01 已审查提交 `e4a315cba571d6dc8c23a25033be492df3c6a3d3`，原票从 `04c42cd` 恢复。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`、`docs/specs/transfer-driver/0001-station-transfer-workbench.md`
- **数据库 / 工程规范**：`docs/DATABASE.md`（L158–L181）、`docs/ENGINEERING.md`（L104–L208）

## 业务结果

1. **装车实发与司机接手**：网点操作员与指定 `TRANSFER_DRIVER` 核对实物并确认装车接手（未装车保留待发，隔离待核异常件禁止装车），记录 `sent_event_id` 与交接保管变更。
2. **到站核对与原子批签**：司机查看本人有效指派批次实发清单；目标驿站站长与司机当面核对后，一次提交批量签收正常件（原子追加逐票 `received_event_id` 与交接事件，保管转入驿站）。
3. **现场差异与已批准破损件核对**：对破损、缺件、错件（含无应收条目的现场错件）逐票登记 `transfer_check` 与 `parcel_exception`；经收件人同意继续配送的外包装破损件按既有留证逐票核对接收并保留当面验收标记；严格校验司机账号绑定档案、所属驿站与幂等重放。

## 验收场景

- [x] 20 件实发到站后，站长一次批签 18 件正常件、逐票登记 1 件破损拒收与 1 件缺失，仅 18 件转入驿站保管，拒收与缺件均不进入驿站正常库存。
- [x] 非本人司机、已被替换司机、外驿站站长或驿站分拣员尝试验收/接手均被拒绝；同一操作键重复签收返回原结果且不重复记账。

- [x] 未装车件留网点待发，隔离件与直派件不能由司机接走；已批准外包装破损件凭既有证据单独签收，保留当面验收标记。
- [x] 无应收错件留运单与现场证据；无虚假网点收回。并发同键提交只记一次，同键变更清单返回 409。差异写入失败时回滚全部签收、交接、差异与回执。

## 验收记录

- **Source Branch / Source Commit** `codex/pickup-station-02-receiving` · `8049f70ed6bf43e426d7b08c9fff81d3bd995c31`
- **Changed Files** `pickupstation/TransferHandoverController.java` 提供司机确认、操作员实发、站长签收及清单入口，`TransferHandovers.java` 编排事务和角色校验，`TransferHandoverRecords.java` 维护分拨清单与差异；`fulfillment/TransferCustody.java` 写履约、实际保管和异常；`TransferReceivingHttpTests.java` 覆盖实际 HTTP 与落库。
- **Tests / Test Results** 在 `delivery/` 运行 `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' '-Dtest=TransferReceivingHttpTests' test`。红灯在基线上命中司机工作台预期 200、实际 403，退出 1，见 `logs/ps02-red.log`。开发期定向通过 1 项，退出 0，见 `logs/ps02-focused.log`。
- **Tests / Test Results** 在 `delivery/` 运行 `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify`。后端全量 129 项通过，0 失败、0 错误、0 跳过，打包通过，退出 0，见 `logs/ps02-verify.log`。真实 HTTP 使用随机端口、合成账号、独立 Testcontainers MySQL 8.4.13、`--default-time-zone=+08:00`、`--innodb-use-native-aio=OFF`。宿主运行时为 JBR 25，项目编译目标 Java 21。
- **Tests / Test Results** 在 `web/` 执行 `npm ci`、`node --test tests/*.test.*` 和 `npm run build`，均退出 0。前端 22 项通过，类型检查与生产构建通过。日志为 `logs/ps02-web-install.log`、`logs/ps02-web-tests.log` 和 `logs/ps02-web-build.log`。
- **开发者自检** 复核岗位、所属单位、司机绑定和重放前授权。对照实际 SQL 检查回执占位、排序锁序及异常写入的原子性。最终差异通过 `git diff --check`。
- **Unverified Items / Blockers** 待独立 Review、浏览器和实体扫码枪验收。破损批准通过 MySQL 合成记录驱动，待接入上游真实收件人批准流程。开发阻塞无。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/pickup-station-02-receiving` 提交 `8049f70ed` / `f2d35212`，基线 `e4a315cb`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无代码阻塞发现（核对权限、锁序、原子批签与差异回滚、V19 复用无误，后端 129/129 + 前端 22/22 + 构建全部通过）。
- **复审结论**：`PASS`，协调者随合入同步 `docs/ENGINEERING.md` 分拨实发/验收公开路由与 `tickets/STATE.md` 驿站保管/破损批准契约后合入 `main`。

## 交接摘要 (UTF-8)

- **目标与基线** 从已审查 PS-01 接续。实发与实收复用 V19。发出前保管为网点，实发后为司机，驿站接收后以 `PICKUP_STATION` 和 `holder_point_id` 表示，所属驿站通过 `pickup_point.site_unit_id` 定位。破损拒收、缺失和错件保留最后可信交接，交由网点处理。
- **HTTP 契约** 以下路径均位于 `/api/v1/staff`。司机用 `GET /transfer-driver/batches` 和 `GET /transfer-driver/batches/{id}` 查本人批次和逐票进度。网点操作员、调度和目标驿站站长按资源范围使用 `GET /transfer-batches/{id}/handover`。
- **交接提交** 司机先向 `/transfer-driver/batches/{id}/load-confirmations` 或 `/arrival-confirmations` 提交 `expectedVersion` 与 `items`，获取 `confirmationId`。网点操作员以相同清单和确认标识提交 `/transfer-batches/{id}/loads`，站长提交 `/transfer-batches/{id}/receipts`。四个 POST 均传 `Idempotency-Key`。同键、同清单重放原结果。有效岗位及当前指派在重放前重新核对。
- **清单字段** `outcome` 装车用 `SEND`，到站用 `RECEIVE`、`RECEIVE_APPROVED`、`DAMAGED`、`MISSING` 或 `WRONG`。按预期运单传字符串 `waybillNo`。错件填 `observedWaybillNo`，现场无应收条目时省略 `waybillNo`。差异及批准件核对填 `evidence`。批准件单件提交并附 `approvalId`。
- **破损证据** 既有批准使用 V19 的 `parcel_exception` 和 `exception_action`。外包装破损批准由状态 `APPROVED_CONTINUE` 及动作 `RECIPIENT_APPROVED_CONTINUE` 表示，动作保存 `details.damageScope=OUTER_PACKAGING` 和 `details.evidenceRef`。实发与签收事件保留批准、现场确认和当面验收要求。签收要求原实发记录中的放行动作当前仍有效。
- **下一步** 协调者安排独立 Review，并把实际回交、异常后续处理及界面验收交给对应切片。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动** 无。双会话确认和批准记录取值是票内接口实现约定。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则** 无新增全局规则。协调者与上游破损处置及下游回交切片对齐批准动作、驿站保管编码和交接接口后，统一确定模块 Spec 的公开契约记录。
