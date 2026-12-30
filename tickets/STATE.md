# 项目活记忆（STATE）

> 所有新开 Thread 启动时必须与 `AGENTS.md` 一并读取本页；严格 ≤ 100 行、只留当前态、硬约束与待决债，禁写批次流水。历史交付证据见 `.archive/tickets/` 与 Git 历史。

## 当前基线

- **最新主线迁移**：`V42__restore_pending_returns_and_assignment_events.sql`（PR #58，`3501982`）。
- **活跃子票**：2026-12-30 共配网点收口见 `tickets/active/fulfillment/08-b2b-scope-final.md`，尚待批次验收；已合入票据（PR #39 / #44 / #56 / #57 / #58 等）均已归档至 `.archive/tickets/`。延后二期需求见 `tickets/backlog/`。
- **当前产品形态（收口集成分支，尚未宣称合入主线）**：面向多品牌共配网点老板，仅做实物交接、派件运营与计件派费；上游应到数据当前模拟导入。
  - 保留：入站扫码精确地址分区与补分、片区负责人/请假/替班自动分配、调度逐票/批量改派、本人扫码领件/签收（含代收与本地签收凭证）/受阻/一次回库（免二次收货确认）、驿站直送分拨单交接与 6 位取件码核销、员工运单追溯与凭证核验、Outbox 异步投递与妥投自动默认费、只追加派费台账/历史红冲/按日漏账对账、Prometheus 指标与故障演练面板（仅 `demo-showcase` 开启）。
  - 已退役移除：AI 客服（ADR-049）、ETA 与在途位置（ADR-048 / V36）、扩展偏好时间窗/放门口/联系偏好（V37）、转运司机角色（ADR-050 / V38）、配送草案/精确班次/趟次表及人工关趟（V41 / PR #54, #57）、独立收件人端/专用身份与公开查询、三段码分区、任意人工派费/新扣减、驿站货架展示与新改上门诉求、GEO 最近/围栏入口（ADR-051；旧 Flyway 表列与历史流水原样保留）。
- **最新关键变化（V39–V42）**：V39 出勤（`courier_leave`/`area_substitute`）、V40 直记负责人与领件事件（`parcel.assigned_worker_id`/`assigned_event_id`/`pickup_event_id`）、V41 删草案/班次/趟次表、V42 修复问题回库与分配事件一致性（单票/批量/离线请求须绑定本次领取事件）。前向删表无法随 Git 回退数据库，升级测试需保持覆盖历史迁移链。

## 已生效的长期硬约束

| 维度 | 强制约束（一票否决边界） |
| --- | --- |
| 锁序防死锁 | 写事务用 `READ_COMMITTED`，严格按 `operation_receipt → parcel → parcel_authorization(仅 STATION_TRANSFER) → receipt/area/agreement/pickup_point (FOR SHARE) → parcel_exception (FOR UPDATE) → worker_profile → transfer_batch (FOR UPDATE)`（锁 `parcel` 后只读 `inbound_quarantine`）；禁持 `worker_profile` 锁后反锁 `parcel`；Redisson 锁须在 `@Transactional` 外获取与释放。上门链不再使用 `parcel_authorization` 与已删除的 V41 表。 |
| 领件与出勤 | 在岗按请假、替班和片区负责人判定；随后登记的请假不回写存量，由调度处理「请假未领」。领件、改派、签收、受阻和回库均按包裹行锁校验，且签收/受阻/回库须匹配本次领取事件防旧请求误操作重领件。 |
| Redis 缓存 | 热点只读缓存（片区等）读前先核归属与权限（保同构 404），随机抖动 TTL + 短 TTL 空值哨兵；写入口在 `@Transactional` 内注册 `AFTER_COMMIT` 轮换代际命名空间（或键含版本号），Redis 故障静默回源 MySQL。 |
| 驿站保管 | 驿站直送无转运司机（ADR-050），在途保管归 `NETWORK`、站长实收转 `PICKUP_STATION`（`holder_point_id=pickup_point.id`，`holder_unit_id`/`holder_worker_id` 为 `NULL`），拒收件由网点操作员本人扫码一次收回；确认可取（保留 `SHELVE` 命令及 READY 结果）在站锁下签发同站唯一 6 位 `pickup_code`（核销释放授权，过期由后端 `expiresAt` 决定）；`MISSING` 绝不生成伪回交；不展示货架或新增改上门诉求，旧货架请求/历史异常及动作保留；待分配门禁只排除历史 `HOME_DELIVERY_REQUESTED`，不改变其他开放异常阻断。 |
| 幂等占位 | 可重试写入口先在 `operation_receipt` 做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并校验 SHA-256 `request_hash`，重放前先核归属。MQ 去重（`mq_consume_dedup`）用 `INSERT ... ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED`，严禁用 `INSERT IGNORE` 后直接 `FOR UPDATE`（防锁升级死锁）。 |
| 派费与对账 | `settlement_ledger` 严格只追加不改删（禁 `UPDATE`/`DELETE`），妥投事实按配置默认费自动入账、按日补记漏账；仅对历史扣减插正数 `APPEAL_REVERSAL` 引用 `ref_ledger_id`；`settlement:waybill:{waybill}` 分布式锁须在 `@Transactional` 外获取与释放。 |
| 治理与限流 | `TraceIdFilter` 维护 `X-Trace-Id` 与 MDC `traceId`（`finally` 必清理，禁改 `X-Request-Id` 及员工资源授权边界）；三类隔离线程池须配 `spring.task.execution.mode=force` 保留 `applicationTaskExecutor`；`sentinel-core` 仅将非 `ApiProblems.Failure`/`SecurityException`/4xx 的 5xx 系统异常计入熔断。 |
| 电商拦截 | 签名回调只受理绑定且启用的网点；开放拦截待办阻止新领件或分拨授权；已实领件可正常回库且不恢复授权；回调不生成伪交接或公开查询入口。 |
| 地址及员工授权 | 精确街道+小区/楼栋只忽略空白，保留期、栋，不以品牌/段码/单街道推断；未知冲突交人工补分。旧路由码不读写、不参与分区，旧请求指纹只在已提交记录的兼容重放中校验。员工按岗位/网点/实物归属授权，退役的收件人身份不得访问员工入口；真实 `RECIPIENT` 保管状态保留。 |
| 时间与运单 | 业务时间全链路锁定 `+08:00`（`BeijingTime.now()`、JDBC `connectionTimeZone=%2B08:00`、MySQL `--default-time-zone=+08:00`）；`waybill_no` 用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。 |
| 容器与环境 | Docker / Testcontainers `mysql:8.4.13` 必带 `--innodb-use-native-aio=OFF`；`TestcontainersConfiguration` 用 JVM 单例容器 + 每上下文独立库；所有有限命令必设超时。 |
| 迁移与单测 | Flyway 升级测试断言目标 `version = '<target>' AND success = 1`，禁硬编码 `ORDER BY installed_rank DESC LIMIT 1` 为最新版本号；`delivery/pom.xml` 仅配 `maven-surefire-plugin`，新集成测试须以 `*Tests.java` 命名（禁 `*IT.java`）。 |
| 文档规范 | 改 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md` 必须跑 `node scripts/sync-doc-toc.mjs`（CI 校验）；派工、审查门禁与归档规则统一见 `docs/ORCHESTRATION.md`。 |

## 待决事项与外部边界

- **架构演进边界（ADR-047）**：保留 `JdbcClient + Flyway` 与现有锁序演进；MQ 演示/离线默认 `LocalRocketMqTransport`（目标外部 RocketMQ）；定时对账当前为 Spring `@Scheduled` 默认关闭（目标外部 XXL-JOB 管理端）；签收凭证为本地卷存储（非对象存储）。
- **外部联调未验证项**：真实硬件扫码枪、真实承运商签名密钥、外部 RocketMQ Broker 与 XXL-JOB 管理端。
- **待确认 / 待补测**：① S10 司机兼岗演示账号收敛涉及共享夹具与大量测试，待单独确认；② 精确地址补分、并发抢领、旧收件人身份拒绝、跨网点/跨站隔离、自动派费与旧红冲待整批 E2E 复验。
