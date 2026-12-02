# 03 拒收回库、驿站库存备货核销与改上门诉求

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`、`fulfillment/0002`（链接：`../../../docs/specs/pickup-station/0001-transfer-and-receiving.md`）

**状态** `merged`（可选：`ready-for-agent` | `in-progress` | `dev-complete` | `batch-verified` | `merged` | `blocked`）

**前置依赖 / Worktree** 基于已合入 `pickup-station-0001/02` 的 `b61e7a6528d0dd7f54759bd3820e480c5ccaab4f`，工作树分支 `codex/pickup-station-03-return-pickup`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`、`docs/specs/fulfillment/0002-exception-ownership-and-recovery.md`
- **数据库 / 工程规范**：`docs/DATABASE.md`（L158–L181）、`docs/ENGINEERING.md`（L104–L171）

## 业务结果

1. **拒收实物带回与网点收回**：现场拒收/错件由司机实际接回或原车带回并留证，网点操作员实际扫码收回后实物保管才转回网点并记录 `returned_event_id`；缺件保持最后可信交接与待查状态，绝不生成虚假回交事件。
2. **驿站库存、备货上架与自取核销**：本站库存直接从 `parcel` 保管与履约状态读取（无独立库存台账）；站长与本站分拣员可对本站已实收自取件上架/标记备好（分拣员严禁验收、拒收或核销）；站长交付取件人后写入 `delivery_result` 与保管交出，支持操作键重放幂等。
3. **改上门诉求登记**：站长登记待取件的改上门诉求与时间交由网点跟进，登记后原自取约定、实物保管与有效授权继续保持不变。

## 验收场景

- [x] 破损拒收件经司机接回并由网点操作员扫码收回后保管转回网点，司机本趟结清；缺件保留待查异常，无回交事件。
- [x] 站长/分拣员备货后收件人可查待取状态与站点信息；站长核销自取后更新 `delivery_result` 与保管；分拣员越权核销/验收或乙站操作甲站包裹被拒绝。

## 验收记录

- **Source Branch / Source Commit** `codex/pickup-station-03-return-pickup` / `1275a1b7145c2174c18fd4d115f5c00598f82524`。
- **Changed Files** `TransferReturns` 及现有分拨入口、`TransferCustody`、`StationPickups`、`StationPickupController`、`RecipientParcels`、收件人页面和状态映射、`StationPickupClosureHttpTests`。
- **Tests / Test Results** 从 `delivery/` 先执行 `. ..\scripts\use-local-tools.ps1`。工作树内脚本未切换系统 JDK 17，实际使用本机 JetBrains Runtime 25，按项目配置以 `release 21` 编译。Testcontainers 使用隔离的 `mysql:8.4.13`，启动参数为 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF`。
  - `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' '-Dtest=StationPickupClosureHttpTests' test`，退出码 0，1 条真实 HTTP 端到端用例通过。核对破损、可匹配与无应收条目的错件、缺件、跨岗/跨单位、库存分页筛选、备货、核销重放、改上门原事实保留，以及两位收件人独立会话。日志 `logs/ps03-http-final.log`。
  - 初次定向测试把缺件的所有履约事件计为 1，实际同时存在发布与实发事件。修正后直接断言实发/回交流水、最后可信交接、回交字段及缺件异常操作记录。日志 `logs/ps03-http.log`。
  - 全量 `.\mvnw.cmd '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify`，退出码 0，135 项全通过（失败、错误、跳过均为 0），后端打包成功。日志 `logs/ps03-verify-final.log`。
  - 前端 `npm.cmd run build`，退出码 0，类型检查和生产构建通过。日志 `logs/ps03-web-build.log`。
  - 前端 `node --test tests/courierWorkbench.test.mjs tests/planningDraftPage.test.mjs tests/stationTime.test.ts`，退出码 0，22 项全通过。日志 `logs/ps03-web-test.log`。
  - 开发自检已对照实际差异与暂存范围，确认 V18/V19 及 ETA 趟次表无改动，`git diff --cached --check` 退出码 0。
- **Unverified Items / Blockers** 开发无阻塞。浏览器、实体扫码枪、用户现场验收与独立 Review 待后续批次。改上门已持久化网点 OPEN 跟进记录，通用异常工作台及调度履约改约流程属后续范围。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/pickup-station-03-return-pickup` 提交 `1275a1b7` / `52dc91b`，基线 `b61e7a65`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无代码阻塞发现（独立复跑 `StationPickupClosureHttpTests` 1/1 通过，后端 135/135 + 前端 22/22 + 构建全部通过）。
- **复审结论**：`PASS`，已协调解决 `RecipientParcels.java` 与 `ETA-02` 共享导入并按清单同步 `docs/ENGINEERING.md` 与 `tickets/STATE.md` 后合入 `main`。

## 交接摘要 (UTF-8)

- **目标与基线** 从 `b61e7a6` 接续网点发车和驿站实收，复用 V19 表结构完成回交、驿站备货核销和改上门诉求登记。
- **回交与结清** 司机带回和原网点扫码收回分别留证；匹配到本批实际在途条目的扫码实物记录 `returned_event_id`，未能匹配的错件按 `transfer_check` 所关联异常留两次凭证。与该错件同时登记的预期件保留自己的最后可信保管。批次还有计划未发或实发待核对条目时继续待处理；全批核对且应带回实物均已收回后进入 `CLOSED`，缺件异常继续待查。
- **后续验收** 按本票的源码提交做独立审查，按 PS-04 的范围完成浏览器、扫码交互及实体扫码枪验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动** 无。
- **合入需同步 `docs/ENGINEERING.md` 的公开路由**（实际路径统一带 `/api/v1` 前缀）
  - `POST /staff/transfer-driver/batches/{id}/return-confirmations` 与 `POST /staff/transfer-batches/{batchId}/return-receipts`，提交字符串 `expectedVersion`、`differenceId`、`waybillNo`、`evidence`，分别由当前指派司机与原网点操作员提交。分拨明细 `differences[].returnStatus` 显示回交进度。
  - `GET /staff/pickup-stations/{stationId}/inventory`，支持 `page`、`pageSize`、`waybillNo` 和 `status=RECEIVED|READY`。站长与分拣员可查询本站。
  - `POST /staff/pickup-stations/{stationId}/shelvings`，站长或分拣员提交 `waybillNo` 和可选 `shelf`。
  - `POST /staff/pickup-stations/{stationId}/pickup-confirmations`，站长实际交付后提交 `waybillNo`。收件人沿用查件接口，增加 `STATION_PICKUP_READY` 和 `STATION_PICKED_UP`，可展示点位快照。
  - `POST /staff/pickup-stations/{stationId}/home-delivery-requests`，站长提交 `waybillNo` 和 `reason`；网点待办由 `parcel_exception` 和 `exception_action` 承接。
  - 上述写入均须 `Idempotency-Key`。同步路由后运行 `node scripts/sync-doc-toc.mjs` 并核对目录。
- **合入需同步 `tickets/STATE.md`** 更新 PS-03 里程碑和子票状态，从待交付能力移除已交付的回交/备货/核销；晋升缺件保留最后可信交接、错件按实际扫码匹配、回交锁序、备货与核销事实来源，以及改上门诉求保留原约定/保管/授权的规则。
