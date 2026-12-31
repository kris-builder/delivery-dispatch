# 并发、一致性与性能对照实验报告（历史版本）

> **历史实验，不是当前版本性能证明。** 实测基线为 2026-12-24 的 V1–V34 数据模型，原始套件及结果在提交 [`b5ed765`](https://github.com/kris-builder/delivery-dispatch/tree/b5ed7658c383772441c94c296ec85f8b338809e3)。V41 后趟次/班次已退役，旧套件移至 `.archive/experiments/pre-v41`，当前 main 不可直接复跑；下面命令仅在原始版本隔离工作树中作为历史复现说明，未重新运行。新版本需独立复测，不把旧结果标为当前。

本文档记录 `delivery-dispatch` 在**真实 MySQL 8.4.13 + 真实 Redis 7（Testcontainers 隔离容器）**环境下执行 6 类核心并发、缓存、消息幂等与故障恢复实验的实测数据、复现命令、关键机制分析及实测暴露的性能瓶颈。所有数据均由自动化实验套件实时采集，无任何估算、挑选或虚构值。

## 一、实验环境与一键复现

### 硬件与运行时基线

| 项目 | 实测配置 |
| --- | --- |
| 执行时间（北京时间） | `2026-12-24 15:08:41 +08:00` |
| 宿主机操作系统 | Microsoft Windows NT 10.0.26300.0 |
| 逻辑 CPU 核心数 | 32 核 |
| JDK 版本 | Java `21.0.13.1`（Amazon Corretto 21） |
| 数据库引擎 | `mysql:8.4.13`（`--default-time-zone=+08:00 --innodb-use-native-aio=OFF --max-connections=500`，Flyway V1–V34） |
| 缓存引擎 | `redis:7-alpine` |
| 应用配置说明 | Spring Boot 4.2.0 内嵌 Tomcat（随机端口），关闭后台定时轮询避免干扰 MySQL `Com_select` 计数；单次实验内上调 Sentinel QPS 阈值以测出真实存储与锁上限（Sentinel 限流本身由 `perf/jmeter/delivery-rate-limit-verify.jmx` 与 `GovernanceTests` 独立验证）；场景 4A/4B 均在正式采样前执行对称的 16 并发 × 3 轮未计入预热 |

### 一键复现命令

在仓库根目录执行（需已安装 Docker 与 Java 21）：

```powershell
powershell -ExecutionPolicy Bypass -File .\perf\run-experiments.ps1
```

实验代码位置：
- 主实验套件（场景 1/2/3/4A/4C/5/6）：`delivery/src/test/java/org/example/delivery/PerformanceExperimentRunner.java`
- Redis 关闭对照基线（场景 4B）：`delivery/src/test/java/org/example/delivery/PerformanceExperimentRedisOffRunner.java`
- 执行脚本与结果合并：`perf/run-experiments.ps1`（输出无 BOM UTF-8 JSON 落在系统临时目录 `delivery-perf-experiments/<timestamp>/merged-results.json`）

---

## 二、6 大核心场景实测结果总览

| # | 实验场景 | 核心实测指标 | 一致性与正确性核验 |
| --- | --- | --- | --- |
| 1 | **批量入站扫码**（200 票 / 16 并发） | 吞吐量 **188.00 QPS**，Avg **83.22 ms**，P50 **80.72 ms**，P95 **131.22 ms**，P99 **161.20 ms**，总耗时 **1,063.85 ms**，失败率 **0.0%** | `inbound_receipt` 实落库 **200/200**，无漏扫无重复计件 |
| 2 | **同一运单 100 并发领件**（50 授权重试 + 50 竞争抢领） | 有效首领（201）**1 次**，同人幂等（200）**49 次**，竞争拒绝（403/409）**50 次**，异常/5xx **0 次**；总耗时 **648.03 ms**，P50 **437.77 ms**，P95 **628.10 ms**，P99 **644.19 ms**；MySQL `Innodb_row_lock_waits` 增量 **99 次** | `parcel.stage = OUT_FOR_DELIVERY`、`holder_worker_id` 唯一、`trip_parcel` 活跃行 **1 条**、`COURIER_PICKED_UP` 事件 **1 条** |
| 3 | **50 并发重复签收**（50 个不同幂等键穿透至行锁） | 有效签收（200）**1 次**，状态/归属拒绝（404/409）**49 次**，异常/5xx **0 次**；P50 **95.06 ms**，P95 **130.67 ms** | `parcel_event(DELIVERED_TO_RECIPIENT)` **1 条**，`delivery_result` **1 条**，`settlement_ledger(DELIVERY_FEE)` **1 笔** |
| 4 | **Redis 开启 vs 关闭 + 宕机降级**（400 次 / 16 并发，对称预热） | 见下表：收件人轨迹查件 QPS **+35.4%**、P95 **-28.5%**、P99 **-38.4%**、MySQL `Com_select` **-40.0%**；极小表片区列表 MySQL `Com_select` 同样 **-40.0%**，但因 2-RTT 缓存开销端到端 Avg 略增 **+2.7%**（P99 **+7.6%**）；Redis 停机后 50/50 全部 HTTP 200（0% 失败） | 开启命中 **400/400**；关闭旁路 **400/400**；宕机自动降级回源 MySQL 无业务中断 |
| 5 | **消息重复投递**（1 次初投 + 50 次重投：20 串行 + 30 并发） | 总投递 **51 次**，重复投递 **50 次**，全部幂等返回 `DONE` 且 `deliveryFeeCount=1`（0 失败）；Avg **8.99 ms**，P95 **16.54 ms** | `settlement_ledger(DELIVERY_FEE)` 始终 **1 笔**，`mq_consume_dedup.consume_status = DONE` |
| 6 | **服务异常恢复**（暂停消费 → 50 票积压 → 恢复排空） | 故障期积压 **50 条**、派费 **0 笔**；恢复排空耗时 **1,661.27 ms**（排空吞吐 **30.10 msg/s**） | 故障期 6 维巡检精准标出 `errorCount=0, pendingAsyncCount=50`；恢复后待投递 **0 条**、派费 **50 笔**、巡检 **`healthy=true`** |

---

## 三、场景 4 详表：Redis 读缓存开启 vs 关闭 vs 宕机实测对比

在相同 MySQL 8.4.13 容器与相同 16 并发 × 25 轮（共 400 次请求/接口，采样前均做 16 × 3 对称预热）负载下，通过 `delivery.cache.enabled=true`（Redis 7 开启）与 `delivery.cache.enabled=false`（纯直连 MySQL 基线）对比，前后直接读取 MySQL `SHOW GLOBAL STATUS WHERE Variable_name = 'Com_select'` 统计数据库查询精确增量（`SHOW GLOBAL STATUS` 自身计入 `Com_show_status`，不影响 `Com_select`）：

### 3.1 收件人包裹详情 `GET /api/v1/me/parcels/{parcelId}`（多表轨迹与协议关联）

| 指标 | Redis 开启 (`enabled=true`) | Redis 关闭 (`enabled=false`) | 实测变化 |
| --- | --- | --- | --- |
| 吞吐量（QPS） | **848.37** | 626.44 | **+35.4%** |
| 平均延迟（Avg） | **18.30 ms** | 24.57 ms | **-25.5%** |
| P50 延迟 | **18.47 ms** | 23.52 ms | **-21.5%** |
| P95 延迟 | **23.45 ms** | 32.80 ms | **-28.5%** |
| P99 延迟 | **25.49 ms** | 41.38 ms | **-38.4%** |
| MySQL `Com_select` 总增量 | **1,200 次** | 2,000 次 | **-40.0%** |
| 单请求 MySQL SELECT 次数 | **3.0 次/req** | 5.0 次/req | **减少 2 次轨迹/协议关联查询（业务 SELECT -50.0%）** |
| ReadCache 命中 / 旁路 | 400 hit / 0 bypass | 0 hit / 400 bypass | 100% 命中 |

### 3.2 网点片区列表 `GET /api/v1/staff/areas?page=1&pageSize=20`（极小配置表对照）

| 指标 | Redis 开启 (`enabled=true`) | Redis 关闭 (`enabled=false`) | 实测变化 |
| --- | --- | --- | --- |
| 吞吐量（QPS） | 732.56 | **770.72** | -5.0% |
| 平均延迟（Avg） | 20.94 ms | **20.39 ms** | +2.7% |
| P50 延迟 | 20.38 ms | **20.25 ms** | +0.6% |
| P95 延迟 | 27.22 ms | **24.57 ms** | +10.8% |
| P99 延迟 | 30.15 ms | **28.02 ms** | +7.6% |
| MySQL `Com_select` 总增量 | **1,200 次** | 2,000 次 | **-40.0%** |
| 单请求 MySQL SELECT 次数 | **3.0 次/req** | 5.0 次/req | **减少 `COUNT(*)` + 关联分页查询（业务 SELECT -50.0%）** |
| ReadCache 命中 / 旁路 | 400 hit / 0 bypass | 0 hit / 400 bypass | 100% 命中 |

> 注：在 N = 400 的样本规模下，P99 对应第 4 慢的请求，对单次 GC 或容器网络抖动较为敏感。更关键的结构性原因见下文第四节第 2 条。

#### 3.2.1 精简评估专项复测：2 片区（极小表）vs 200 片区（分页表）多轮对照（2026-12-25）

复现命令：`./mvnw.cmd -B -ntp -Duser.timezone=Asia/Shanghai -Dtest=StationAreasCacheBenchmarkRunner test`（同一 MySQL 8.4.13 + Redis 7 容器、16 并发 × 25 轮 = 400 请求/轮、对称预热 16 × 3、连续 3 轮，错误率均为 **0.0%**）：

| 数据集与路径 | 模式 | Round 1–3 吞吐（QPS） | 中位 QPS | Round 1–3 P95（ms） | 中位 P95 | MySQL `Com_select`/req |
| --- | --- | --- | ---: | --- | ---: | ---: |
| 2 片区 (`page=1&pageSize=20`) | Cache ON | 566.32 / 598.04 / 675.42 | 598.04 | 33.26 / 34.63 / 31.91 | 33.26 ms | **3.00** (1,200) |
| 2 片区 (`page=1&pageSize=20`) | Cache OFF | 783.51 / 731.79 / 735.82 | **735.82** | 24.60 / 25.42 / 27.24 | **25.42 ms** | 5.00 (2,000) |
| 200 片区 (`page=5&pageSize=20`) | Cache ON | 811.34 / 801.26 / 742.95 | **801.26** | 22.69 / 22.75 / 38.76 | **22.75 ms** | **3.00** (1,200) |
| 200 片区 (`page=5&pageSize=20`) | Cache OFF | 799.02 / 678.78 / 865.04 | 799.02 | 24.88 / 29.62 / 21.80 | 24.88 ms | 5.00 (2,000) |

- **结论与取舍**：在极小表（2 行）下，2-RTT Redis 往返开销高于 InnoDB Buffer Pool 直查（Cache OFF 中位 QPS 高 23.0%、P95 低 23.6%）；在 200 片区分页集下，Cache ON 中位 QPS 持平（+0.3%）、中位 P95 略降（-8.6%），并持续将 MySQL `Com_select` 降低 **40.0%**（业务 SELECT 降 50.0%）。结合项目 `tickets/STATE.md` 既有缓存约定（`areas:` 代际命名空间与 `AreaRules` 共享失效语义）及对照实验完整性，**保留 `StationQueries.areas` 读缓存实现**，不连带删除地址匹配缓存或实验套件，并将本组边界数据作为面审可复验对照保留。

### 3.3 Redis 突发宕机降级验证（`REDIS.stop()`，50 次请求 `GET /api/v1/me/parcels/{parcelId}`）

| 指标 | 实测结果 |
| --- | --- |
| HTTP 200 成功率 | **50 / 50（100%，错误率 0.0%）** |
| 平均延迟（Avg） | **517.43 ms** |
| P95 延迟 | **526.27 ms** |

---

## 四、技术决策与实测瓶颈分析（面向面试追问）

### 1. 为什么核心写路径坚持用 MySQL 行锁而不是只靠 Redis 分布式锁？
- **场景 2 & 3 实证**：100 个并发领件请求同时打到同一运单，MySQL `Innodb_row_lock_waits` 精确增加 **99 次**，说明所有竞争请求均在 `READ_COMMITTED` 下按固定加锁顺序（`operation_receipt -> delivery_plan -> parcel -> parcel_authorization -> ...`）被 InnoDB 行锁严格串行化，最终精确产出 **1 次有效领件**、**0 次 5xx**、**0 脏数据**。
- **反例（如果不加行锁 / 仅用 Redis 锁）**：若不加数据库行锁与条件状态迁移，两笔并发签收会同时读到 `OUT_FOR_DELIVERY` 并写入两条 `DELIVERED_TO_RECIPIENT` 与两笔派费；若仅靠 Redis 锁，一旦发生 GC STW、锁 TTL 过期或主从切换，仍会出现双写。因此本系统将 **MySQL 事务 + 行锁 + 唯一约束作为正确性底线**，Redis 分布式锁仅作为可选前置削峰层（`delivery.redis.distributed-lock.enabled`）。

### 2. Redis 在本系统中到底解决了什么？为什么开启后仍有 3 次/请求的 MySQL `Com_select`？
- **解决的问题**：
  1. 在多表关联的轨迹查件热点（`GET /api/v1/me/parcels/{parcelId}`）上，实测将吞吐提升 **+35.4%**、P95 降低 **-28.5%**、P99 降低 **-38.4%**，并将数据库业务 SELECT 砍半（**-50.0%**，总 `Com_select` **-40.0%**）。
  2. 通过版本号/代数键（`generation`）在 `afterCommit` 管道旋转失效，避免先删缓存再写库引发的脏读。
  3. 取件码防爆破通过 Redis Lua 原子滑动窗口实现多实例共享状态与重启持久化（见 `PickupCodeAttempts` 与 `CoreConcurrencyHttpTests`）。
- **精确拆解开启 Redis 后仍保留的 3 次 `Com_select`/req**：
  - **收件人详情**（`RecipientParcels.detail`）：**2 次必需的业务查询**（① `parcel FORCE INDEX (ix_parcel_recipient_phone)` 实时校验归属权与版本号，防枚举 404 绝不交给可能滞后的缓存；② `delivery_result` 实时校验最新签收/凭证下载状态）+ **1 次 JDBC 框架查询**（`SELECT @@session.transaction_isolation`，由 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)` 显式指定隔离级别触发 MySQL Connector/J 查询当前会话隔离级别）。Redis 缓存命中的是 `loadProjection` 中 2 次较重的协议/轨迹关联查询（业务 SELECT 从 4 次降为 2 次，即 **-50.0%**）。
  - **片区列表**（`StationQueries.areas`）：**2 次必需的安全校验查询**（① `EmployeeAccounts.isCurrent` 核对账号未被禁用/改密；② `StationAccess.requireNetworkStaff` 核对网点归属）+ **1 次 JDBC `SELECT @@session.transaction_isolation`**。Redis 省去了 `queryPage` 中的 `COUNT(*)` 与分页关联查询（业务 SELECT 同样从 4 次降为 2 次，即 **-50.0%**）。
- **为什么极小表（`staffStationAreas`）开启 Redis 后延迟反增 +0.55 ms？**
  - 这是非常真实的缓存边界实测：`ReadCache` 为保证写后命名空间原子失效，每次读会执行“先 `GET generation` + 再 `GET key`”共 **2 次跨容器 Redis RTT** 与 JSON 反序列化。当目标表只有几行且 100% 命中 MySQL InnoDB Buffer Pool 时，2 次 Redis 往返开销与 2 次纯内存小表查询相当甚至略高；而在多表轨迹查询或数据量增长导致磁盘 I/O / 锁竞争加剧时，Redis 的削峰与减库收益立竿见影。

### 3. 100 个请求同时操作同一张运单，瓶颈在哪里？
- 场景 2 实测 100 并发竞争同一运单时，P95 上升至 **628.10 ms**（显著高于非热点批量扫码的 131.22 ms）。瓶颈在于 **单行热点串行排队（99 次 InnoDB 行锁等待）**，而非 CPU 或带宽。
- 实际业务中末端单票不会有 100 名快递员同时扫同一件，这种极端压测验证的是**“在最坏热点下系统只会变慢排队，绝不会产生双领、死锁或 5xx”**。

### 4. 实测暴露的三个真实可优化瓶颈
1. **Redis 宕机期间的回源退化（Avg 517.43 ms）**：场景 4C 实测显示，当 Redis 容器突然停止时，系统虽然保持 **0% 错误率**，但每次请求都会在 `ReadCache.scope()` / `read()` 尝试连接已失联的 Redis，触发 ~500 ms 客户端连接失败耗时。线上演进方向是给 `ReadCache` 增加轻量级**本地熔断冷却窗口**（如连续失败 3 次后 5 秒内直接跳过 Redis 直连 MySQL，再半开探测恢复），可将宕机期 P95 从 ~526 ms 拉回到直连基线的 ~33 ms。
2. **只读事务显式隔离级别与 2-RTT 缓存开销**：`SELECT @@session.transaction_isolation` 在只读接口中占了总 `Com_select` 的 1/3（且 `ReadCache` 读需 2 次 Redis RTT）。演进方向：① MySQL 默认已是 `REPEATABLE_READ`，只读方法可去掉冗余显式声明或开启连接级缓存；② `ReadCache` 可用单条 Lua 脚本合并 `GET generation + GET key` 为 1-RTT，对片区这类低频写小表可配合短 TTL 本地缓存（Caffeine）。
3. **故障积压排空吞吐（30.10 msg/s）**：场景 6 中 `OutboxRelay.resumeAndRelay` 为保证事务边界简单与单库锁竞争可控，采用单线程逐条 `REQUIRES_NEW` 投递，50 条积压耗时 1.66 s。若单网点积压扩大到万级，演进方向是按 `parcel_id` 分片并行消费（不同运单无行锁冲突）并支持批量 `FETCH` + 有界工作池投递。
