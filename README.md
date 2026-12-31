# 快递末端派件网点运营管理系统

面向**多品牌共配网点老板**的末端派件运营系统，由调度员、操作员、配送员和合作驿站员工操作。以模拟上游应到数据为起点，呈现**到站扫码/精确地址分区和补分 → 负责人领件 → 签收、代收、受阻或一次回库（另有驿站交接和领取）→ 员工运单追溯、凭证及计件派费对账**的闭环。所有履约事实以 MySQL 已提交记录为准，任意一票均可查清**当前由谁保管、下一步由谁处理、有没有计费**。

不做寄件和上游运输、总部/独立收件人或门店系统、完整理赔/财务、AI 客服及 ETA。当前真实承运商与生产部署未验证。

## 1. 现场启动与一批新货演示顺序

前置条件：PowerShell 7.4+、Docker Compose（支持 `up --wait`）。以下命令使用独立 Compose 项目与空业务数据启动**现场模式（`-SetupOnly`）**，仅初始化合成账号、网点、片区负责人与地址规则，**不预置历史履约结果**。

**已有数据库升级前提（非在线滚动升级）：** 已有数据库若需执行 V43–V54 中任何尚未应用的迁移，必须安排停机窗口，先停止所有旧应用实例、后台写入、消息消费/Relay 与对账任务，确认没有写流量，并取得经过隔离恢复验证的完整数据库备份，再由单一迁移进程执行并核验 V54 成功及 23 张活动表。V44、V46–V54 为 Java 迁移；MySQL DDL 自动提交，迁移可能部分成功，不能靠 Git 或事务整体回滚。失败立即保持停写并按经验证的备份及恢复方案处理，不盲目 `flyway repair` 或手工标记成功；迁移核验完成后才启动新版本。全新隔离演示库可正常启动，不涉及既有库升级。详见 [数据库迁移保护](docs/DATABASE.md)。

```powershell
pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName delivery-interview-live -EnvFile .env.demo-live -WebPort 5579
```

打开 [员工工作台](http://127.0.0.1:5579)（唯一 Web 入口）。不同角色请使用独立浏览器会话（或退出后切换），员工密码取自本机 `.env.demo-live` 的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`。

1. 用调度员 `dispatcher-zhou` 打开「入站批次」，点击「接收新预报（3 票）」，记下批号和三张运单。
2. 用操作员 `operator-xu` 点击「开始扫码」，按第 1、2、1、3 票顺序扫入，再把待补分的第 3 票补到东片区。应只产生 3 笔有效分拣计件。调度从「调度概览」查看待补分、待分配和个人待领明细。
3. 用配送员 `courier-chen` 在「我的派件」逐票扫码。前两票本人签收，第 3 票上传合成凭证并选择家人代收。核对手持清零。
4. 调度刷新批次，核对已签收 3 票。进入「派费结算」按单号核对异步自动产生的三笔流水（配置默认 1.50 元/票，演示合计 4.50 元；消息延迟需重试查询或按日对账）。调度打开员工运单详情，核验实际交付、保管历史和签收凭证。

用新批次分开演示以下场景，避免影响三票签收统计。

- **替班和改派**　在「片区负责人与请假」登记请假，查看「请假未领」。给当天片区设置替班后，只有新入库件自动交给替班人。勾选旧票，填写真实原因再改派。已领件需本人先扫码交回。
- **暂时受阻**　登记联系不上，核对手持和派费不变。联系恢复后签收，受阻提示清除。
- **下班回库**　扫码交回两件当日未派完件，其余三件分别按联系不上、地址错误、拒收交回。核对手持减少五票，普通件可复领，三件进入问题处理。操作员或调度核实后填写处理结果，核对记录和再次领取条件。
- **技术演练**　调度登录后在员工端访问 `/?view=observability`，演练功能仍受服务端权限及演示配置限制。

> 异常返站与合成历史履约回放请使用独立 Compose 项目与卷运行 `pwsh -File scripts/demo.ps1`（默认端口 `5517`），与现场新预报互不串单。详见 [容器化演示与环境边界](#5-现场新预报历史样例与外部依赖边界)。

## 2. 履约主流程与当前架构

### 核心履约状态与保管流转

```mermaid
flowchart LR
  A["上游预报 EXPECTED"] -->|"操作员入站扫码（幂等计件）"| B["在站/待补分 IN_STATION / PENDING_AREA"]
  B -->|"片区匹配且有人在岗，或调度手动分配"| C["已分配待领"]
  C -->|"负责人扫码领取"| D["配送中 OUT_FOR_DELIVERY"]
  D -->|"本人或代收签收"| E["已签收 DELIVERED"]
  D -->|"登记受阻，实物仍在手中"| F["受阻 OUT_FOR_DELIVERY"]
  F -->|"临时障碍解除后签收"| E
  D -->|"本人扫码普通回库，保留负责人"| C
  F -->|"本人扫码问题回库"| G["网点保管 IN_STATION，待核实"]
  G -->|"核实可重派且无拦截"| C
  E -->|"同事务写入 outbox_event"| H["Outbox 异步投递 → 消费去重 → 每票派费流水"]
```

### 现有系统架构（区分当前实现与目标演进）

```mermaid
flowchart TD
  Browser["Vue 3 前端（Nginx 反向代理 /api/v1）"] --> Java["Spring Boot 4 / Java 21 单体核心（JdbcClient + Flyway V1–V54）"]
  Java --> MySQL["MySQL 8.4（履约状态 / operation_receipt / outbox_event / settlement_ledger）"]
  Java --> Redis["Redis 7（只读缓存 / 取件码 Lua 防爆破 / Redisson 锁）"]
  Java --> ProofFS["服务端本地私有目录 DELIVERY_PROOF_ROOT（Docker 卷 proof-demo-data，非对象存储）"]
  Java -->|"OutboxRelay（当前演示/离线：LocalRocketMqTransport 进程内替身；目标：外部 RocketMQ）"| MQ["消费去重 mq_consume_dedup → 派费入账 / 滞留预警 / DLQ"]
  Java -->|"定时对账（当前：Spring @Scheduled 默认关闭；目标：外部 XXL-JOB 执行器）"| Reconcile["SettlementReconcileJob#runTPlusOne"]
```

### 历史页面实测截图（合成数据，非本轮复验）

[跨角色逐票追溯](docs/screenshots/21-live-cross-role-trace.png) · [调度概览](docs/screenshots/02-dispatcher-overview.png)。

## 3. 两个核心技术问题与机制

1. **并发改派、领取与重复提交**。上门件写事务使用 `READ_COMMITTED`。先用操作回执的唯一键和请求指纹识别重试，再按 ID 锁定包裹并核对当前归属、保管人和状态。签收、受阻和回库还须匹配本次领件事件，防止上一次领取时的延迟请求影响重领后的同一票。业务写入失败时回执一同回滚。
2. **异步派费可靠投递与只追加账本（Transactional Outbox + 消费去重 + 红冲对账）**：履约签收与 `outbox_event` 同事务提交，`OutboxRelay` 支持故障演练暂停/恢复与受控重复投递；消费端经 `mq_consume_dedup` 去重，`settlement_ledger` 严格只追加（妥投事实按配置默认费率入账，按日对账补记漏账，既有扣减可红冲但无新扣减或任意人工金额入账），对账区分只读查差异与确认补差。

## 4. 历史性能实验

以下数字来自实验记录对应版本，本次收口后的性能还需复测。旧收件人查询组已经替换为员工查询组，不能直接比较两者；当前脚本与结果不可视作原报告的原样复现。

- **真实 MySQL 8.4 + Redis 7 并发与故障实验**（完整数据与边界分析见 [docs/PERFORMANCE_EXPERIMENTS.md](docs/PERFORMANCE_EXPERIMENTS.md)，旧基准仅供历史对照；当前版本须独立复测）：
  - 批量入站扫码（200 票 / 16 并发）：**188.00 QPS**，P95 **131.22 ms**，错误率 **0.0%**，实落库 200/200。
  - 同一运单 100 并发抢领：首领 `201` **1 次**、同人幂等 `200` **49 次**、竞争拒绝 **50 次**、`Innodb_row_lock_waits` +99、0 脏写。
  - 50 并发不同幂等键重复签收 & 50 次重复消息投递：最终 `delivery_result` 与 `settlement_ledger(DELIVERY_FEE)` 均严格 **1 笔**。
  - Redis 读缓存历史对照（旧收件人入口已退役，不可作为员工查询现行性能）：收件人多表轨迹查件 QPS **+35.4%**、P95 **-28.5%**、MySQL `Com_select` **-40.0%**；片区分页专项 3 轮复测（`StationAreasCacheBenchmarkRunner`）证实 2 片区极小表直查更快（P95 25.42 ms vs 33.26 ms），200 片区分页集下缓存使中位 P95 略降（22.75 ms vs 24.88 ms）且 `Com_select` 降 **-40.0%**；Redis 宕机 50/50 全部 `HTTP 200` 回源不中断。
- **JMeter 压测与 Sentinel 限流**（脚本与详情见 [perf/jmeter/README.md](perf/jmeter/README.md)）：核心三链路基准汇总 **115.38 QPS**、P99 **87 ms**、0% 错误；100 并发派费台账突刺精准放行 100 次、限流 `429 RATE_LIMITED` 200 次、0 次 5xx。

## 5. 现场新预报、历史样例与外部依赖边界

| 分类 | 启动/运行方式 | 包含的数据与能力边界 |
| --- | --- | --- |
| **现场新预报（面试主演示）** | `pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName <独立项目名> -EnvFile <独立env> -WebPort <空闲端口>` | 仅初始化账号、网点、片区负责人和规则；业务运单全部现场创建，不含预置履约结果。故障演练开关仅在 `demo-showcase` profile 开启，`prod` profile 启动即拒绝开启且直接调用演练接口返回 `403 FAULT_DEMO_DISABLED`。 |
| **历史履约样例** | `pwsh -File scripts/demo.ps1`（可选叠加 `scripts/seed-settlement-demo.ps1`） | 独立 Compose 项目（默认 `delivery-interview-a`、端口 `5517`）与独立卷；预置 `000726080001`–`000726080008` 已签收/派送中/受阻/在站/驿站待分拨样例，用于单独回放。费账脚本只核对已有合成妥投派费与补记，不生成扣减样例。 |
| **签收凭证存储与访问权限** | `compose.demo.yaml` 挂载本地卷 `proof-demo-data -> /data/delivery-proofs`（`DELIVERY_PROOF_ROOT`） | **本地文件系统存储，未接入 OSS/S3 对象存储**。配送员可在「我的派件」对 `OUT_FOR_DELIVERY` 上门件上传 JPEG/PNG/WebP（≤6MB，经 `POST /api/v1/staff/parcels/{id}/proof`），签收时关联 `objectKey`。本网点调度、操作员或与该票保管/交付相关的配送员经实时权限校验可下载；越权与不存在返回 `404`。原件缺失、作废或过期时仅提示「签收凭证已登记，请联系网点核验原件。」，日常调度 UI 不提供物理删凭证按钮。 |
| **外部模拟与未接入项** | 离线与演示默认启用进程内替身 | 消息投递默认 `LocalRocketMqTransport`（未连外部 RocketMQ Broker）；定时对账当前为 Spring `@Scheduled`（默认关闭，未接外部 XXL-JOB 管理端）。真实硬件扫码枪、承运商签名密钥与外部 RocketMQ/XXL-JOB 保留为外部联调项。 |

## 6. 本地验证与测试入口

本地如使用仓库离线便携工具链，在终端先执行 `. ./scripts/use-local-tools.ps1`（加载 Corretto 21）。完整 CI 门禁见 [.github/workflows/ci.yml](.github/workflows/ci.yml)。

```powershell
# 1. 前端单测 + 类型检查与生产构建
Push-Location web
try { npm ci && node --test tests/*.test.* && npm run build } finally { Pop-Location }

# 2. 后端集成测试（真实 MySQL/Redis Testcontainers，全量 verify 或 -Dtest=<测试类>）
Push-Location delivery
try { .\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify } finally { Pop-Location }

# 3. 文档目录校验与独立容器冒烟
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

脚本用于核对三票签收和员工凭证授权、筛选后批量签收与异常返站、恢复投递和重复消息去重、旧收件人入口拒绝。截图在 `logs/refinement-abc-screens/`。本轮尚待真实 MySQL/Redis/浏览器复验。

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
| [AGENTS.md](AGENTS.md) | 仓库协作规则与目录权限说明 |
