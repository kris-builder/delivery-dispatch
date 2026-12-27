# 快递末端派件网点运营管理系统

面向快递末端网点的**调度员、操作员、配送员**与**收件人**，围绕一批现场到达网点的新运单完整呈现**到站扫码分拣 → 授权领件 → 上门/代收/失败返站 → 签收凭证与每票派费 → 收件人查件与只读 AI 客服**的闭环。所有履约事实以 MySQL 已提交记录为准，任意一票均可查清**当前由谁保管、下一步由谁处理、有没有计费**。

## 1. 现场启动与一批新货演示顺序

前置条件：PowerShell 7.4+、Docker Compose（支持 `up --wait`）。以下命令使用独立 Compose 项目与空业务数据启动**现场模式（`-SetupOnly`）**，仅初始化合成账号、网点、片区、当天班次运力与地址规则，**不预置历史履约结果**。

```powershell
pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName delivery-interview-live -EnvFile .env.demo-live -WebPort 5579
```

打开 [员工端](http://127.0.0.1:5579) 与 [收件人端](http://127.0.0.1:5579/recipient.html)。不同角色请使用独立浏览器会话（或退出后切换），员工密码取自本机 `.env.demo-live` 的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`。

1. **调度员（`dispatcher-zhou`）**：进入「入站批次」点击「接收新预报（3 票）」，记下新批号与 3 张新运单（实收 0、签收 0）。
2. **操作员（`operator-xu`）**：选中该批点击「开始扫码」，按第 1、2、1、3 票顺序扫码（重扫自动识别且不重复计件）；退出扫码后在默认展开的「补分与返站」中将第 3 票补分到东片区，确认今日有效分拣件数为 3 件、当天在岗固定配送员获得领件授权。
3. **配送员（`courier-chen`）**：在统一的「今日任务」工作台扫码领件 3 票；先签收 2 票后点击「结束今日派送」触发 `HTTP 409` 未结件拦截；第 3 票可选上传合成签收图并选择「家人代收」确认签收，再次关趟返回 `200`。
4. **调度员与收件人核验**：调度员刷新批次核对「已签收 3 / 3」并「逐票追溯」（或进入「派费结算」按本批运单号查询每票派费流水，合计 4.50 元）；收件人以张先生登录收件人端核对第 3 票的家人代收记录、签收凭证与当前运单 AI 客服，且看不到他人运单。

> 异常返站与历史回放（含预置扣减/申诉冲正）请使用独立 Compose 项目与卷运行 `pwsh -File scripts/demo.ps1`（默认端口 `5517`），与现场新预报互不串单。详见 [容器化演示与环境边界](#5-现场新预报历史样例与外部依赖边界)。

## 2. 履约主流程与当前架构

### 核心履约状态与保管流转

```mermaid
flowchart LR
  A["上游预报 EXPECTED"] -->|"操作员入站扫码（幂等计件）"| B["在站/待补分 IN_STATION / PENDING_AREA"]
  B -->|"自动匹配或人工补分 + 当班在岗授权"| C["待领件 READY"]
  C -->|"配送员扫码领件（首票建趟）"| D["配送中 OUT_FOR_DELIVERY"]
  D -->|"本人/家人/门卫签收（可选上传凭证）"| E["已签收 DELIVERED"]
  D -->|"登记失败（仍由配送员保管）"| F["待返站 PENDING_STATION_RETURN"]
  F -->|"操作员扫码实物收回（不自动重授）"| G["网点已收回 STATION_RETURNED"]
  E -->|"同事务写入 outbox_event"| H["Outbox 异步投递 → 消费去重 → 每票派费流水"]
```

### 现有系统架构（区分当前实现与目标演进）

```mermaid
flowchart TD
  Browser["Vue 3 前端（Nginx 反向代理 /api/v1）"] --> Java["Spring Boot 4 / Java 21 单体核心（JdbcClient + Flyway V1-V34）"]
  Java --> MySQL["MySQL 8.4（履约状态 / operation_receipt / outbox_event / settlement_ledger）"]
  Java --> Redis["Redis 7（只读缓存 / 取件码 Lua 防爆破 / 在途位置 / GEO / Redisson 锁）"]
  Java --> ProofFS["服务端本地私有目录 DELIVERY_PROOF_ROOT（Docker 卷 proof-demo-data，非对象存储）"]
  Java -->|"OutboxRelay（当前演示/离线：LocalRocketMqTransport 进程内替身；目标：外部 RocketMQ）"| MQ["消费去重 mq_consume_dedup → 派费入账 / 滞留预警 / DLQ"]
  Java -->|"定时对账（当前：Spring @Scheduled 默认关闭；目标：外部 XXL-JOB 执行器）"| Reconcile["SettlementReconcileJob#runTPlusOne"]
  Java -->|"crossLanguageExecutor + Sentinel 5s 超时降级 + HMAC 作用域令牌"| PyAI["独立 Python FastAPI + LangGraph 客服服务（零 MySQL 依赖，仅调 Java 只读 Facade）"]
```

### 真实页面实测截图（合成数据）

| 调度批次追溯与统一详情 | 失败返站与网点扫码收回 | 收件人查件、代收凭证与客服 |
| --- | --- | --- |
| [跨角色逐票追溯](docs/screenshots/21-live-cross-role-trace.png) · [调度概览](docs/screenshots/02-dispatcher-overview.png) | [待返站与网点收回](docs/screenshots/22-return-station-received.png) · [操作员扫码收回](docs/screenshots/13-return-received.png) | [收件人查件与代收凭证](docs/screenshots/23-recipient-family-proof.png) · [收件人客服](docs/screenshots/14-return-support.png) |

## 3. 三个核心技术问题与机制

1. **强一致写入与并发防重（MySQL 行锁 + 幂等回执，而非仅靠 Redis 锁）**：写事务统一 `READ_COMMITTED` 与固定加锁顺序（`operation_receipt -> delivery_plan -> parcel -> parcel_authorization -> ... -> worker_profile -> delivery_trip -> trip_parcel`），以 `operation_receipt` 的 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` + SHA-256 载荷校验保护重复扫码、离线同步与批量签收，100 并发抢领同一运单实测仅 1 次成功、0 死锁、0 次 5xx。
2. **异步派费可靠投递与只追加账本（Transactional Outbox + 消费去重 + 红冲对账）**：履约签收与 `outbox_event` 同事务提交，`OutboxRelay` 支持故障演练暂停/恢复与受控重复投递；消费端经 `mq_consume_dedup` 去重，`settlement_ledger` 严格只追加（每票派费、扣减、申诉冲正、对账补记均留痕），人工对账区分只读查差异与二次确认补差。
3. **只读隔离与降级可控的 AI 客服（80% Java 核心 + 20% Python 编排）**：`ai-agent-service/` 严禁直连核心 MySQL，仅凭内部服务令牌与 HMAC 运单作用域令牌调用 Java 只读 Facade（脱敏门牌、手机号、取件码与原始凭证）；Java 侧以有界线程池 + Sentinel 5s 超时熔断保护，异常或无模型密钥时降级返回 `HTTP 200` 规则核实结果。

## 4. 实测数据摘要（可一键复验）

- **真实 MySQL 8.4 + Redis 7 并发与故障实验**（完整数据与边界分析见 [docs/PERFORMANCE_EXPERIMENTS.md](docs/PERFORMANCE_EXPERIMENTS.md)，复现命令 `powershell -ExecutionPolicy Bypass -File .\perf\run-experiments.ps1`）：
  - 批量入站扫码（200 票 / 16 并发）：**188.00 QPS**，P95 **131.22 ms**，错误率 **0.0%**，实落库 200/200。
  - 同一运单 100 并发抢领：首领 `201` **1 次**、同人幂等 `200` **49 次**、竞争拒绝 **50 次**、`Innodb_row_lock_waits` +99、0 脏写。
  - 50 并发不同幂等键重复签收 & 50 次重复消息投递：最终 `delivery_result` 与 `settlement_ledger(DELIVERY_FEE)` 均严格 **1 笔**。
  - Redis 读缓存对照：收件人多表轨迹查件 QPS **+35.4%**、P95 **-28.5%**、MySQL `Com_select` **-40.0%**；片区分页专项 3 轮复测（`StationAreasCacheBenchmarkRunner`）证实 2 片区极小表直查更快（P95 25.42 ms vs 33.26 ms），200 片区分页集下缓存使中位 P95 略降（22.75 ms vs 24.88 ms）且 `Com_select` 降 **-40.0%**；Redis 宕机 50/50 全部 `HTTP 200` 回源不中断。
- **JMeter 压测与 Sentinel 限流**（脚本与详情见 [perf/jmeter/README.md](perf/jmeter/README.md)）：核心三链路基准汇总 **115.38 QPS**、P99 **87 ms**、0% 错误；100 并发派费台账突刺精准放行 100 次、限流 `429 RATE_LIMITED` 200 次、0 次 5xx。
- **AI 客服评测**（详情与复跑命令见 [ai-agent-service/README.md](ai-agent-service/README.md) 与 [ai-agent-service/eval/report.md](ai-agent-service/eval/report.md)）：120 条离线确定性评测通过 **120 / 120**（越权/写操作拦截率 100%、PII 泄漏率 0%）；可选模型重排与历史双模式报告独立保留，不将离线规则成绩等同于模型成绩。

## 5. 现场新预报、历史样例与外部依赖边界

| 分类 | 启动/运行方式 | 包含的数据与能力边界 |
| --- | --- | --- |
| **现场新预报（面试主演示）** | `pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName <独立项目名> -EnvFile <独立env> -WebPort <空闲端口>` | 仅初始化账号、网点、片区、当天班次运力和规则；业务运单全部现场创建，不含预置履约结果。故障演练开关仅在 `demo-showcase` profile 开启，`prod` profile 启动即拒绝开启且直接调用演练接口返回 `403 FAULT_DEMO_DISABLED`。 |
| **历史样例与冲正回放** | `pwsh -File scripts/demo.ps1`（可选叠加 `scripts/seed-settlement-demo.ps1`） | 独立 Compose 项目（默认 `delivery-interview-a`、端口 `5517`）与独立卷；预置 `000726080001`–`000726080008` 返站/在途/草案及 `000726080007` 扣减冲正样例，用于单独回放。 |
| **签收凭证存储与访问权限** | `compose.demo.yaml` 挂载本地卷 `proof-demo-data -> /data/delivery-proofs`（`DELIVERY_PROOF_ROOT`） | **本地文件系统存储，未接入 OSS/S3 对象存储**。配送员可在「本趟投递」对 `OUT_FOR_DELIVERY` 上门件上传 JPEG/PNG/WebP（≤6MB，经 `POST /api/v1/staff/parcels/{id}/proof`），签收时关联 `objectKey`。本网点员工与归属收件人经服务端实时权限校验可查看/下载原件，跨收件人/跨网点返回同构 `404`。原件缺失、作废或过期时仅提示「签收凭证已登记，请联系网点核验原件。」，日常调度 UI 不提供物理删凭证按钮。 |
| **外部模拟与未接入项** | 离线与演示默认启用进程内替身 | 消息投递默认 `LocalRocketMqTransport`（未连外部 RocketMQ Broker）；定时对账当前为 Spring `@Scheduled`（默认关闭，未接外部 XXL-JOB 管理端）；验证码使用演示收件箱；AI 客服默认关闭外部模型。真实硬件扫码枪、承运商签名密钥、高德实网、外部 RocketMQ/XXL-JOB 与生产大模型 API Key 保留为外部联调项。 |

## 6. 本地验证与测试入口

本地如使用仓库离线便携工具链，在终端先执行 `. ./scripts/use-local-tools.ps1`（加载 Corretto 21）。完整 CI 门禁见 [.github/workflows/ci.yml](.github/workflows/ci.yml)。

```powershell
# 1. 前端单测 + 类型检查与生产构建
Push-Location web
try { npm ci && node --test tests/*.test.* && npm run build } finally { Pop-Location }

# 2. 后端集成测试（真实 MySQL/Redis Testcontainers，全量 verify 或 -Dtest=<测试类>）
Push-Location delivery
try { .\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify } finally { Pop-Location }

# 3. Python AI 客服单测与离线评测
Push-Location ai-agent-service
try { python -m pytest && python eval/run_eval.py --mode offline } finally { Pop-Location }

# 4. 文档目录校验与独立容器冒烟
node scripts/sync-doc-toc.mjs --check
pwsh -File scripts/demo.ps1 -Action Smoke -WebPort 5533
```

### 浏览器回归

在仓库根目录使用独立的离线演示项目。脚本会创建合成运单，并短暂暂停该实例的 Outbox 投递。需要 Playwright 和 Chromium。若 Playwright 安装在仓库外，将 `LIVE_PLAYWRIGHT` 设为其 `index.mjs` 的绝对路径。使用已安装的 Edge 时设置 `$env:LIVE_CHANNEL = 'msedge'`。

```powershell
$env:LIVE_PROJECT = 'delivery-interview-check'
$env:LIVE_ENV = '.env.demo-check'
pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName $env:LIVE_PROJECT -EnvFile $env:LIVE_ENV -WebPort 5595
if ($LASTEXITCODE -ne 0) { throw '演示环境启动失败' }
node web/tests/refinement-abc.e2e.mjs
```

脚本依次核对三票签收和凭证归属、筛选后批量签收与异常返站、恢复投递和重复消息去重。截图在 `logs/refinement-abc-screens/`。同一手机号重复登录有一分钟间隔，连续执行其他查件脚本时请留出间隔。

源码本地冒烟（非容器）启动顺序：复制 `.env.example` 为 `.env` 填本地随机密码 → `docker compose up -d --wait mysql redis` → `delivery/` 执行 `.\mvnw.cmd '-Dspring-boot.run.profiles=local,identity-demo' spring-boot:run` → `web/` 执行 `npm ci && npm run dev`。

## 7. 详细文档索引

| 文档 | 用途 |
| --- | --- |
| [docs/PROJECT.md](docs/PROJECT.md) | 项目目标、角色范围与阶段划分 |
| [docs/ROADMAP.md](docs/ROADMAP.md) | 历史阶段里程碑、演进记录与验收索引 |
| [docs/MODULES.md](docs/MODULES.md) | 模块职责边界、实体归属与业务流 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 技术栈、事务/锁序边界与 ADR 决策记录 |
| [docs/DATABASE.md](docs/DATABASE.md) | 核心表结构、索引、Flyway 迁移与写入约束 |
| [docs/ENGINEERING.md](docs/ENGINEERING.md) | REST API 契约、权限隔离、北京时间与测试规范 |
| [docs/PERFORMANCE_EXPERIMENTS.md](docs/PERFORMANCE_EXPERIMENTS.md) | 6 场景真实 MySQL/Redis 并发、缓存对照与故障恢复报告 |
| [docs/specs/README.md](docs/specs/README.md) | 各业务模块 Spec 与 Ticket 命名索引 |
| [ai-agent-service/README.md](ai-agent-service/README.md) | AI 客服隔离架构、流式接口与离线/模型评测说明 |
| [AGENTS.md](AGENTS.md) | 仓库协作规则与目录权限说明 |
