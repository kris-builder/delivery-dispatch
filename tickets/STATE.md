# 项目活记忆（STATE）

> 所有新开 Thread 启动时必须与 `AGENTS.md` 一并读取本页；严格 ≤ 100 行、只留当前态、硬约束与待决债，禁写批次流水。历史交付证据见 `.archive/tickets/` 与 Git 历史。

## 当前基线

- **最新主线迁移**：`V55__Retire_monetary_settlement.java`（[PR #63](https://github.com/kris-builder/delivery-dispatch/pull/63) 已合入 main，`4073a8a`）。成功应用 V55 后为 21 张活动表（18 张业务表 + 3 张可靠性表；不含 Flyway 历史及可选归档）。PR CI [#136](https://github.com/kris-builder/delivery-dispatch/actions/runs/53003260938)（head `2b01795`）与主线 CI [#137](https://github.com/kris-builder/delivery-dispatch/actions/runs/53005564788) 均通过：后端 292/292、前端 65/65、Linux Compose smoke；合并树与验收树一致。
- **当前交接入口**：业务收口 PR #60、界面与片区负责人 PR #61、数据库收敛 PR #62、金额结算退役 PR #63 均已合入主线。交付证据见 `tickets/active/fulfillment/08-b2b-scope-final.md`、`tickets/active/fulfillment/20261231-s5-issue-cases-and-final-verification.md` 和 [V55 执行票据](active/settlement/02-v55-retire-settlement.md)。历史基线与中间阶段不作为新 Thread 起点；待办见本页及 `tickets/backlog/`。
- **当前产品边界（已合入，冻结）**：金额结算整体退役，保留网点履约、快递员和轻量驿站；服务对象仍是多品牌共配网点老板，上游数据仍为模拟导入。已有用户数据库未迁移；完整真实浏览器多角色闭环、真实 JMeter 性能实测待验。
  - 保留：入站扫码精确地址分区与补分、片区负责人/请假/替班自动分配、调度逐票/批量改派、本人扫码领件/签收（含代收与本地签收凭证）/受阻/一次回库（免二次收货确认）、驿站直送分拨单交接与 6 位取件码核销、员工运单追溯与凭证核验、Outbox 异步投递与 6 小时/24 小时滞留检查、只读有效分拣/实际妥投/当前明确归属未结异常工作量、Prometheus 指标与故障演练面板（仅 `demo-showcase` 开启）。
  - 已退役移除：AI 客服（ADR-049）、ETA 与在途位置（ADR-048 / V36）、扩展偏好时间窗/放门口/联系偏好（V37）、转运司机角色（ADR-050 / V38）、配送草案/精确班次/趟次及人工关趟（V41）、独立收件人端/专用身份与公开查询、三段码分区、金额结算（派费、定价、入账、红冲、对账，V55）、驿站货架展示与新改上门诉求、GEO 最近/围栏入口（ADR-051）。V43–V55 已按受保护迁移退出退役结构及合并旧表，历史来源、事件、凭证和回执按 DATABASE.md 保留，不应将旧表列当现行写入模型。
- **最新关键变化（V43–V55）**：V43–V45 清理退役空表、空列与模拟通知；V46–V49 合并片区固定负责人、驿站与取件点、员工主体；V50 实收与计件统一；V51–V52 当前任务入 `parcel`、版本化快照入 `parcel_event`、投递尝试与结果归入 `delivery_action`；V53 活动驿站授权并入 `transfer_item`；V54 异常归 `issue_case`/`issue_action`；V55 退出两张金额表，零金额工作量从履约事实只读派生。现行字段、锁序和表清单以 [DATABASE.md](../docs/DATABASE.md) 为准。

## 已生效的长期硬约束

| 维度 | 强制约束（一票否决边界） |
| --- | --- |
| 锁序防死锁 | 写事务用 `READ_COMMITTED`，严格按 `operation_receipt → parcel → transfer_item → inbound_receipt/delivery_area/org_unit (FOR SHARE) → issue_case (FOR UPDATE) → employee → transfer_batch (FOR UPDATE)`；同票当前驿站授权锁定 `transfer_item`，禁持 `employee` 锁后反锁 `parcel`。 |
| 领件与出勤 | 在岗按请假、替班和片区负责人判定；随后登记的请假不回写存量，由调度处理「请假未领」。领件、改派、签收、受阻和回库均按包裹行锁校验，且签收/受阻/回库须匹配本次领取事件防旧请求误操作重领件。 |
| Redis 缓存 | 热点只读缓存（片区等）读前先核归属与权限（保同构 404），随机抖动 TTL + 短 TTL 空值哨兵；写入口在 `@Transactional` 内注册 `AFTER_COMMIT` 轮换代际命名空间（或键含版本号），Redis 故障静默回源 MySQL。 |
| 驿站保管 | 驿站直送无转运司机（ADR-050），在途保管归 `NETWORK`；站长实收转 `PICKUP_STATION`（`holder_station_id=org_unit.id`，`holder_unit_id`/`holder_employee_id` 为 `NULL`），拒收件由网点操作员本人扫码一次收回。V53 有效权限在 `transfer_item`；确认可取（历史 `SHELVE` 命令及 READY 结果）在站锁下签发同站唯一 6 位码，过期以服务端 `expiresAt` 为准且未核销仍占用，实物回库或核销才释放；`MISSING` 不生成伪回交。旧货架请求及历史异常动作保留，不展示货架或新增改上门诉求；待分配门禁仅排除历史 `HOME_DELIVERY_REQUESTED`，其余开放异常仍按现行规则阻断。 |
| 幂等占位 | 可重试写入口先在 `operation_receipt` 做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并校验 SHA-256 `request_hash`，重放前先核归属。MQ 去重（`mq_consume_dedup`）用 `INSERT ... ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED`，严禁用 `INSERT IGNORE` 后直接 `FOR UPDATE`（防锁升级死锁）。 |
| 作业量与金额 | 仅从实际作业源事实派生：有效分拣、本人有效妥投、当前明确归属的未结异常；不把驿站核销算进配送员、不给员工推定过错。V55 退役金额结算及其独有依赖，任何非空或异常结构的旧账表在首次 DDL 前阻断，不擅自清空。 |
| 治理与限流 | `TraceIdFilter` 维护 `X-Trace-Id` 与 MDC `traceId`（`finally` 必清理，禁改 `X-Request-Id` 及员工资源授权边界）；三类隔离线程池须配 `spring.task.execution.mode=force` 保留 `applicationTaskExecutor`；`sentinel-core` 仅将非 `ApiProblems.Failure`/`SecurityException`/4xx 的 5xx 系统异常计入熔断。 |
| 电商拦截 | 签名回调只受理绑定且启用的网点；开放拦截待办阻止新领件或分拨授权；已实领件可正常回库且不恢复授权；回调不生成伪交接或公开查询入口。 |
| 地址及员工授权 | 精确街道+小区/楼栋只忽略空白，保留期、栋，不以品牌/段码/单街道推断；未知冲突交人工补分。旧路由码不读写、不参与分区，旧请求指纹只在已提交记录的兼容重放中校验。员工按岗位/网点/实物归属授权，退役的收件人身份不得访问员工入口；真实 `RECIPIENT` 保管状态保留。 |
| 时间与运单 | 业务时间全链路锁定 `+08:00`（`BeijingTime.now()`、JDBC `connectionTimeZone=%2B08:00`、MySQL `--default-time-zone=+08:00`）；`waybill_no` 用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。 |
| 容器与环境 | Docker / Testcontainers `mysql:8.4.13` 必带 `--innodb-use-native-aio=OFF`；`TestcontainersConfiguration` 用 JVM 单例容器 + 每上下文独立库；所有有限命令必设超时。 |
| 迁移与单测 | Flyway 升级测试断言 `version = '<target>' AND success = 1`，禁硬编码最新 installed_rank；新集成测试以 `*Tests.java` 命名（Surefire）。跨 V43–V55 升级现有库须停机停写、验证可恢复的完整备份；MySQL DDL 自动提交，失败停止并按备份恢复/核验，不盲目 repair、标成功或滚动升级。既有用户库未迁移。 |
| 文档规范 | 改 `ENGINEERING.md` / `DATABASE.md` / `ARCHITECTURE.md` 必须跑 `node scripts/sync-doc-toc.mjs`（CI 校验）；派工、审查门禁与归档规则统一见 `docs/ORCHESTRATION.md`。 |

## 待决事项与外部边界

- **架构演进边界（ADR-047）**：保留 `JdbcClient + Flyway` 与现有锁序演进；MQ 演示/离线默认 `LocalRocketMqTransport`（目标外部 RocketMQ）；签收凭证为本地卷存储（非对象存储）。
- **外部联调未验证项**：真实硬件扫码枪、真实承运商签名密钥、外部 RocketMQ Broker。
- **待确认 / 待补测**：当前版本完整真实浏览器多角色业务闭环（包括地址补分、本人领件/回库、跨网点/跨站拒绝、人员作业量及滞留工单）；真实 JMeter 性能实测；现有数据库停机升级必须另获授权与备份验证。CI/隔离 MySQL 与 Compose 证据不是生产部署或真实外部联调。
