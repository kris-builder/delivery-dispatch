# 架构设计

业务目标见[项目手册](PROJECT.md)，模块归属见[模块设计](MODULES.md)，表结构见[数据库设计](DATABASE.md)，接口与测试规范见[工程规范](ENGINEERING.md)。当前入口见 [README](../README.md#7-详细文档索引)。

## 快速定位目录

- 当前有效决策：L16–L27
- 整体架构：L28–L38
- 技术栈：L39–L45
- 履约写入与重试：L46–L51
- 分配与交接一致性：L52–L58
- 异常待办与可靠投递：L59–L65
- 员工授权与履约事实：L66–L71
- 决策记录：L72–L85

## 当前有效决策

| 范围 | 当前决定 |
| --- | --- |
| 当前分支底座 | 模块化单体 + MySQL（`JdbcClient` + Flyway `V1`–`V55` 增量演进，禁用 MyBatis-Plus 推翻重写）。 |
| 上门分配与回库 | **无草案、无精确班次、无趟次表、无人工关趟**（V41）：按片区负责人、请假与替班（V39）自动分配 `parcel.assigned_employee_id`；调度可逐票/批量改派。配送员扫码领取写入 `pickup_event_id`，普通或问题回库均为本人扫码一次完成交接（免网点二次确认）。 |
| 驿站分拨 | **网点直送驿站单交接，无转运司机**（ADR-050，V38）：在途保管归 `NETWORK`，站长实收才转 `PICKUP_STATION`；拒收/错件由网点操作员本人扫码一次收回。 |
| 身份与业务范围 | 员工按岗位、单位及资源隔离；唯一产品入口是员工工作台。独立收件人 H5、验证码和自助查询/凭证/取件码接口已退役（ADR-051），保留员工授权追溯、凭证、站内核销与真实保管事实。AI 客服已移除（ADR-049）。 |
| 在途与估时 | **ETA 与在途位置已整体移除（ADR-048，V36）**：不做送达时间承诺，员工读实际交付事实。Redis 承接热点只读缓存与取件码 Lua 防爆破。 |
| 异步与滞留预警 | **Transactional Outbox** + `mq_consume_dedup` 消费去重和 DLQ；6 小时未分配、24 小时未妥投检查只在事实仍成立时生成真实异常。离线/演示为进程内替身 `LocalRocketMqTransport`，未联调外部 RocketMQ。 |
| 签收凭证存储 | 服务端本地私有目录 `DELIVERY_PROOF_ROOT`（Docker 卷 `proof-demo-data`），非对象存储。 |

## 整体架构

| 层 | 职责 |
| --- | --- |
| Web 前端（`web/`） | Vue 3 + TypeScript + Vite，Nginx 同源反代 `/api/v1`；仅提供员工工作台（调度/操作员/配送员/驿站）。 |
| Spring Boot 单体（`delivery/`） | 业务/支撑包：`station`、`identity`、`fulfillment`、`courier`、`pickupstation`、`messaging`、`redis`、`governance`、`operation`、`time`、`demo`、`web`。 |
| MySQL 8.4 | V55 目标 21 张现行业务及工程表（不含迁移及可选归档表），以已提交事务为履约和作业事实源；不计算金额。 |
| Redis 7 | 片区等热点只读缓存、取件码防爆破 Lua 脚本；业务事实仍以 MySQL 为准。 |

模块调用关系见[模块依赖](MODULES.md#模块依赖)。

## 技术栈

- **后端**：Java 21、Spring Boot 4.2.0、Spring Security（服务端会话 + CSRF）、Spring JDBC（`JdbcClient`）、Flyway、MySQL 8.4.13、Redis 7、`sentinel-core`、SLF4J + MDC。
- **前端**：Vue 3、TypeScript、Vite、`@zxing/browser` 摄像头扫码，兼容键盘式扫码枪与手工录入。
- **构建与测试**：Maven Wrapper（`maven-surefire-plugin`，集成测试须命名 `*Tests.java`）、JUnit、Testcontainers（JVM 单例 `mysql:8.4.13` 容器 + 每上下文独立库）、Node 内置 `node --test`、Playwright E2E。
- **时区与环境**：全链路锁定北京时间（`Asia/Shanghai` / `+08:00`），MySQL 启动必带 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF`，JDBC 显式携带 `connectionTimeZone=%2B08:00&forceConnectionTimeZoneToSession=true`。本地验证命令见 [README](../README.md#6-本地验证与测试入口)。

## 履约写入与重试

- **显式状态机与入站分区**：`fulfillment` 内状态转移经显式 FSM 校验；仅以「街道 + 小区/楼栋」（`area_rule`）精确匹配有效片区；忽略空白但保留期数、楼栋，缺失/未知/歧义或目标停用则待补分。不从品牌、段码或单街道推断。品牌仅来源标识，历史报文解码只用于核对已提交的旧请求指纹，不参与分区。
- **幂等占位**：可重试写请求携带 `Idempotency-Key`（批量/离线接口逐条携带 `clientEventId`），在事务最先对 `operation_receipt` 执行 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并比对 SHA-256 `request_hash`；重放前先核归属与权限，同键异参返回 `409 IDEMPOTENCY_KEY_REUSED`。
- **异常隔离与作废**：缺单号/破损/清单外件写入 `issue_case`（INBOUND），复核以 `issue_action` 记录，由调度复核放行、退回或报损；错录实收在未交接前可作废并同步扣回 `inbound_receipt` 中的同次计件。

## 分配与交接一致性

- **自动分配与改派**：入站命中片区后按当天生效负责人（替班人优先 → 固定负责人 → 待分配）写入 `parcel.assigned_employee_id` 与 `assigned_event_id`。随后登记的请假不回写存量，由调度在「请假未领」中批量/逐票改派。
- **扫码领取与本次领取校验**：短事务锁包裹后校验本人负责、当日在岗、在站且无阻断，写入 `COURIER_PICKED_UP` 事件、`custody_handover` 与 `pickup_event_id`。签收、受阻与回库均核对本次 `pickup_event_id`，防止重领前的延迟请求误操作当前手持件。
- **受阻与一次回库**：登记受阻后包裹仍由配送员本人手持，可恢复联系后直接签收；普通回库清空 `pickup_event_id` 恢复在站可复领；问题回库登记开放 `DELIVERY_PROBLEM` 待网点调度/操作员核实处理。
- **驿站分拨单交接**：V53 起有效驿站分拨授权直接绑定 `transfer_item`；在途归 `NETWORK`，站长批签正常件转 `PICKUP_STATION`（逐票记缺失/破损/错件差异），拒收由网点操作员本人扫码一次收回；驿站确认可取（历史 `SHELVE` 命令）在站锁下签发同站唯一 6 位取件码，过期未核销仍占用；实物回库或核销事实才释放授权；旧货架 metadata 与重试兼容，不再向当前库存投影。新改上门诉求写入口及 GEO 最近驿站/围栏接口退役，历史事件及坐标保留。

## 异常待办与可靠投递

- 履约事件、异常待办（含电商签名回调 `INTERCEPT_REFUND` / `REROUTE_REQUEST`）与 `outbox_event` 在同一 MySQL 事务提交；事务外 `OutboxRelay` 投递至 `RocketMqTransport`（支持演示故障暂停/恢复与受控重复投递）。
- 消费端以 `mq_consume_dedup` 做 `ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED` 幂等隔离，3 次失败进入 DLQ 并提供授权重放。
- 滞留检查消费时校验阶段和新旧计时；过期且仍符合检查条件才创建异常。业务量按实际实收/交付归属和明确归属的未结异常只读派生，不读写结算表，也不把驿站自提核销计为配送员妥投。
- 治理层配置三类隔离有界线程池（`batchInboundExecutor` `CallerRunsPolicy`、`externalWebhookExecutor` / `crossLanguageExecutor` `AbortPolicy`，配合 `spring.task.execution.mode=force`）、纯 `sentinel-core` 限流/5xx 熔断与 `TraceIdFilter` MDC 全链路 `X-Trace-Id` 透传。

## 员工授权与履约事实

- 员工会话按所属单位、岗位和资源隔离，旧收件人身份不能访问员工受保护入口；没有匿名替代。
- 员工逐票追溯只读 MySQL 一致快照，实际交付及凭证各自校验岗位和运单归属。真实保管方 `RECIPIENT` 仍然保留；旧账号、验证码表与履约事实原样保留。
- 站内取件码、人工核验及 `preference_home_only` 分拨限制仍保留。

## 决策记录

以下为现行关键决策；早期已取代或已合入的 `ADR-001`–`ADR-046` 已完整归档至 [adr-history.md](../.archive/docs/adr-history.md)。

| 决策 | 原因与取舍 | 改动时重验 |
| --- | --- | --- |
| ADR-047 工程化增量补齐与 RocketMQ 选型（2026-12-03） | 保留 `JdbcClient + Flyway` 强一致底座增量演进，引入 FSM、多品牌适配、拦截 Webhook、Redis 治理、RocketMQ + Outbox、只追加派费账本/T+1 对账、线程池/Sentinel/MDC/JMeter。AI 客服条款已被 ADR-049 取代，在途/ETA 条款已被 ADR-048 取代；段码适配、独立收件人链和任意人工费额/扣减已由 ADR-051 进一步收口；金额账本、对账及为其使用的 Redisson 锁在 V55 候选中退役（ADR-053）。 | 历史验证：FSM、Webhook 幂等、Redis 锁与降级、Outbox/MQ 去重与 DLQ、派费红冲与对账。 |
| ADR-048 移除 ETA 与在途位置（2026-12-28） | 末端网点不做送达时间承诺；`V36` 删除 `eta_estimate`、`trip_stop_item`、`trip_stop` 与 `delivery_trip.route_version`，统一读取实际交付事实。当时保留 Redis GEO 围栏、缓存与分布式锁；GEO 最近/围栏入口后由 ADR-051 退役。 | 验升级迁移、实际交付查询归属与无估时文案。 |
| ADR-049 移除 AI 客服、精简收件人查件（2026-12-28） | 删除 Java 客服链路、前端聊天、`ai-agent-service/` 与评测 CI；提取 `RecipientBusinessContacts`；当时退役 `PUT /recipient/preferences`，保留 `homeOnly` 回显和分拨限制；独立收件人链后由 ADR-051 退役，分拨限制仍保留。 | 验无 AI 启动、查件/取件码/业务联系/凭证及分拨拦截。 |
| ADR-050 移除转运司机、网点直送驿站（2026-12-29） | 取消独立转运司机岗位；在途归 `NETWORK`，站长实收转驿站，拒收/错件由网点操作员本人扫码一次收回。`V38` 清除 `transfer_batch.driver_id` 与 `transfer_check.driver_confirmed_at`。 | 验单交接实发/实收/收回、权限隔离与 V37→V38 在途升级保全。 |
| ADR-051 共配网点 B2B 运营边界（2026-12-30） | 面向多品牌共配网点老板；上游应到数据起步，以精确地址分区、实物交接/异常/站内领取、员工凭证与计件派费为闭环。不做运输、寄件、独立收件人/门店、客服理赔、总部结算、完整财务。退役段码分区、独立收件人产品、驿站货架 UI/新改上门诉求、无调用方的 GEO 最近/围栏入口及任意人工费额/新扣减；当时保留妥投默认费、按日漏账补记与旧扣减纠正；金额部分由 ADR-053 退役。 | 验旧入口拒绝、地址缺失/歧义/期数、旧指纹重放、员工/跨网点跨站权限、签收凭证和驿站实物核销、自动派费去重、旧红冲及真实库升级。此条保留当时验收口径，不能作为 V55 现行入口。 |
| ADR-052 仅清理无数据的退役表（2026-12-31） | ADR-051 的业务范围不变。V43 只在 `recipient_login_challenge`、`recipient_account`、`area_grid_rule` 全空时用同一条原子 DDL 退役；发现任一非空则在持久 DDL 前阻断，不删除旧数据。保留原有列与其他表，不改 V1–V42。 | 用隔离 MySQL 8.4 验空库、V42 带履约数据升级与非空保护；操作边界见 [数据库设计](DATABASE.md#v43-升级保护)。 |
| ADR-053 作业事实与金额结算分离（2027-01-01，V55 候选） | 保留完整履约、驿站交接、取件和延时滞留工单；员工与网点按权限只读实际作业量。移除定价、入账、红冲、财务对账及仅服务这些能力的 Redisson 锁；不做新增财务接口。V55 仅在旧金额两表全空且结构正确时退役，不自动清除旧数据。 | 验 V54 空表升级/非空阻断、可追溯且权限隔离的作业量、滞留去重/恢复和退役路由；既有库升级另行批准。 |
