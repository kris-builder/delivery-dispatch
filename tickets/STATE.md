# 项目活记忆（STATE）

> 所有新开 Thread 启动时必须与 `AGENTS.md` 一并读取本页；严格控制在 100 行以内，只写当前态、硬约束与待决债。

## 当前进度

- **里程碑**：**Stage 2 (`V19`)**、**Stage 3 (`V18`)** 与 **Stage 4 #01（`V20` 显式状态机 + 多品牌适配）** 已合入 `main`；当前推进 Stage 4 #02–#04 → Stage 5 Redis/SSE → Stage 6 RocketMQ/预警/派费红冲/XXL-JOB → Stage 7 治理与压测 → **Stage 8 收官 AI 客服（Python `FastAPI + LangGraph`）**。
- **活跃子票**：`tickets/active/fulfillment/01-explicit-fsm-and-brand-adapter.md`（`merged`）、`02-external-intercept-webhook.md` 与 `03-inbound-void-and-plan-revocation.md` 已通过独立审查并集成至 `codex/stage4-integration`，接续 `04-preference-constraint-and-batch-sync.md` 后统一做 Stage 4 批次验收。UI 翻新已随 PR #24 合入主干，前端 24 项测试和驿站浏览器链路通过，实验工作树已清理。
- **基线迁移版本**：`main` 已落地至 `V20__add_parcel_brand_and_grid_code.sql`。

## 已生效的长期决策与隐性约束

| 维度 | 强制约束（一票否决边界） |
| --- | --- |
| 派工与异构 | 派发开发/审查/返修/验收强制走 `t3 thread start` / `send`，以 `t3 thread list --json` 判活；开发用 Codex `gpt-6.2-sol` (`medium`)，审查用跨模型异构。 |
| 锁序防死锁 | 写事务用 `READ_COMMITTED`，严格按 `operation_receipt → delivery_plan/plan_item (parcel_id 升序) → parcel → parcel_authorization → receipt/area/agreement/pickup_point (FOR SHARE) → parcel_exception (FOR UPDATE) → worker_profile → duty_shift/shift_member (FOR SHARE) → transfer_batch (FOR UPDATE) → delivery_trip → trip_parcel (id 升序) → trip_stop/trip_stop_item/eta_estimate`（锁 `parcel` 后只读 `inbound_quarantine`）；`closeTrip` 绝不在持 `worker_profile` 锁后再锁 `parcel`；`EtaRecalculation`（`refresh`/`markReplayPoint`）在 `AFTER_COMMIT` + `REQUIRES_NEW` 仅锁 `delivery_trip (FOR UPDATE) → eta_estimate`，履约写事务提交前必调 `eta.invalidate`。 |
| 驿站保管 | 驿站实收保管为 `holder_kind='PICKUP_STATION'`、`holder_point_id=pickup_point.id`（`holder_unit_id`/`holder_worker_id` 为 `NULL`，归属经 `pickup_point.site_unit_id` 判定，库存直读 `parcel` 无独立台账）；`MISSING` 保持最后可信交接绝不生成回交事件，错件按实际扫码匹配或留双凭证，核销释放 `parcel_authorization`；改上门诉求只写 `parcel_exception`/`exception_action`，保持原自取约定/保管/授权不变；已批准外包装破损件以 `APPROVED_CONTINUE` + `RECIPIENT_APPROVED_CONTINUE` 驱动并写 `IN_PERSON_INSPECTION`。 |
| 幂等占位 | 可重试写入口须先在 `operation_receipt` 做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并校验 SHA-256 `request_hash`；重放前先校验当前单位/领件人归属。 |
| 电商拦截 | 签名回调只受理绑定且启用的网点。开放拦截待办阻止新领件或分拨授权；已实领件可正常回库，回库不恢复授权。内部回调审计事件不单独触发收件人查件可见性。 |
| 防枚举 404 | `RecipientTrackingController` 对不存在与越权访问返回完全同构 `404 RESOURCE_NOT_FOUND`（`requestId` 仅放响应头 `X-Request-Id`）；`RecipientParcels` 用 `REPEATABLE_READ`、`FORCE INDEX (ix_parcel_recipient_phone)`、`CAST(... AS BINARY)` 兼容 `+86` 与本地号；`recipient_login_challenge` 以手机号 SHA-256 为主键，登录端点受 `.anonymous()` 约束。 |
| 时间与运单 | 业务时间全链路锁定 `+08:00`（`BeijingTime.now()`、JDBC `connectionTimeZone=%2B08:00`、MySQL `--default-time-zone=+08:00`）；`waybill_no` 用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。 |
| 容器与环境 | Docker / Testcontainers `mysql:8.4.13` 必须带 `--innodb-use-native-aio=OFF`；`TestcontainersConfiguration` 使用 JVM 单例容器 + 每上下文独立库（`test_N`），避免全量 `verify` 启停 26 个容器；所有有限命令必设超时。 |
| 迁移测试 | Flyway 升级测试断言目标 `version = '<target>' AND success = 1`，严禁硬编码 `ORDER BY installed_rank DESC LIMIT 1` 为最新版本号（防并行迁移合入语义冲突）。 |
| 文档与审查 | 常规避坑优先写本页；开发仅跑定向测试+构建，**Reviewer 只读禁止跑 Maven/Testcontainers**，仅协调者合入 `main` 后跑 1 次全量；知识晋升仅收外部契约/跨模块隐性坑/里程碑，纯文档缺失给 `PASS WITH MERGE CHECKLIST`；每阶段收官协调者**自动流程复盘**；改三大文档须跑 `node scripts/sync-doc-toc.mjs`。 |

## 已知技术债与待决事项

- **架构演进边界（ADR-047）**：保留 `JdbcClient + Flyway` 与现有锁序增量演进（禁用 MyBatis-Plus 推翻重写）；MQ 统一采用 **RocketMQ** + `outbox_event` + `mq_consume_dedup`，定时对账采用 **XXL-JOB**；AI 客服后置至 Stage 8 并严禁 Python 直连核心 MySQL。
- **待交付能力（Stage 4–8）**：Stage 4（`02..04` 电商拦截、入站作废与计划撤销、收货偏好与批量扫码）、Stage 5（Redis GEO/缓存/Redisson/在途 `presence`）、Stage 6（RocketMQ 顺序/延时/DLQ + `settlement_ledger` 红冲 + XXL-JOB T+1 对账）、Stage 7（线程池隔离/Sentinel/MDC TraceID/JMeter 压测）、Stage 8（AI 客服 `tracking/0002` + 离线 Eval）。
- **ROADMAP 待复跑项**：地址补分与发布并发、跨收件人越权与会话失效在合并前批次已测，Wave 2 未在单轮 E2E 中重复覆盖，后续整批回归按需补齐。
- **工程工具链**：T3 Wait 脚本（`scripts/t3-wait.js`）与 `archive-batch.ps1`（注意 `.archive/` 被 `.gitignore` 忽略需 `-f`）沿用现有用法，待有空闲批次再统一优化 `archive-batch.ps1` 的 `-f` 与已删分支兼容。
