# 07 从上游预报到签收的现场批次

**所属 Spec** fulfillment/0001、courier/0001、tracking/0001

**状态** dev-complete

**基线** main@8f9b119，codex/live-batch-delivery。复用 #39、#43 和用户工作树的取件码、凭证、配置防护改动。

## 验收场景

- 仅演示调度可接收不同的合成预报，重试不重建，零实收开始。两票自动分区、一票人工补分，重扫不重复计件。
- 按同一批次展示交接进度。配送员领件、未清关趟拒绝、逐票签收、收件人核对真实交接方式，签收与返站分离。
- 在岗授权、签收凭证、过期码和生产配置按实际测试核对。

## 验收记录

开发前已跑既有工作树的 PickupCodeTtlAndProofTests、PickupCodeAttemptsTests、ProdSafetyCheckTests、GovernanceTests，10 项通过。现场批次改造后，Java 新增及修改的回归涵盖零实收、重放、停用片区、有效班次、核销与凭证。首轮误用 Spring 上下文缓存 2 使部分测试复用账号，修正为 CI 的 1。其后补齐真实在岗排班夹具、兼容旧客服 JSON 和独立测试库对应的 Redis 缓存前缀。最终核销、领件及凭证相关 6 个测试类共 39 项通过。全量本地验证发现旧跨模块断言仍要求「已送达」，已同步核对 SELF 和「本人签收」。完整验证以 PR 最新运行结果为准。

- 前端 `node --test 'tests/*.test.*'` 55 项及 `npm run build` 通过。客服 pytest 62 项和离线合成回归 120/120 通过。文档目录检查通过。
- 独立 Compose 使用 `-SetupOnly`，不装载历史订单。Edge 执行 `node web/tests/live-batch.e2e.mjs`，两批 LIVE-520978730036、LIVE-937349589540 从预报 0 实收到三张签收回执。首批模拟提交后丢响应，刷新重试得到原批。重复扫码、人工补分、三票领取、2/3 关趟拒绝、3/3 关趟成功、末票重发、调度追溯、张先生可见家人代收及看不到李女士运单均通过。
- 测试通过 MySQL 只读查询核对每批 3 条有效分拣、3 票各 1 笔派费共 4.50 元。分拣记录与派费不等同工资。截图保存在本地 logs/live-batch-screens，环境、密码和日志不提交。
- PR [#44](https://github.com/kris-builder/delivery-dispatch/pull/44) 首轮历史场景冒烟仍断言旧的“当面”文案。改为同时核对查件 SELF、客服事实 SELF 和本人签收回答。独立执行 `scripts/demo.ps1 -Action Smoke -WebPort 5589` 通过并已清理临时项目。Wave1 跨模块签收回归单独通过。
- 未验实际扫码枪、外部模型、短信、生产部署和外部消息中间件。核验额度限单 JVM。取件码以外的站长人工交接保留，依赖现场核验。
- 精简与现场演示改造（`refactor/delivery-refinement`，Batch 1–5）已在独立 `-SetupOnly` 项目 `delivery-interview-refinement`（端口 `5589`）通过三组现场 E2E：A 场景 `LIVE-108000775683`（3/3 签收、409→200 关趟、合成 PNG 凭证归属 200 / 跨收件人 404、3 有效分拣件数、3 票每票派费 4.50 元）、B 场景 `LIVE-387097740088`（失败→待返站→网点扫码收回→重扫 409、2/3 统计且 `STATION_RETURNED` 不计入待领件、仅 2 笔派费 3.00 元）、C 场景 `LIVE-665659910554`（`LocalRocketMqTransport` 进程内替身下暂停本实例 Outbox 投递→签收积压 `outbox:40` 0 派费→恢复投递 1 笔 1.50 元→受控重复投递去重仍为 1 笔）；另复跑 `live-batch.e2e.mjs`（两批 `LIVE-803324660916`、`LIVE-480862297048` 互不串单）与 `offlineQueue.e2e.mjs` 通过。真实外部 RocketMQ Broker、XXL-JOB 管理端与对象存储未验证。

## Review 发现

用户指定 T3 Codex Sol 只读复核。初审 0 项 P1、5 项 P2。已增加并发核验额度预占和事务清理，站长必须显式确认运单和收件人手机号已核验，事件留痕且不重置失败，凭证按票隔离并鉴权下载，批次复用候领 SQL，预报请求号按账号网点在同标签页保存。复审未发现 P1。另补充停用人员过滤、站长确认及异步账本限时等待，单实例核验额度的限制保留。
