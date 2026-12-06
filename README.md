# 快递末端派件网点运营管理系统

网点负责入站分拣、直派、分拨和异常跟进。下属驿站负责本站实物验收、保管、备货和自取核销。现已完成网点直派 MVP、阶段 2 · 驿站轻量协作、阶段 3 · 基础动态 ETA、阶段 4 · 履约收口、阶段 5 · Redis 治理与在途位置（V24）、阶段 6 · Outbox/RocketMQ 滞留预警与派费对账补偿（V26）及阶段 7 · 工程治理底座与本地 JMeter 压测验收（V27）。当前已具备工程治理、限流熔断与链路追踪护栏，下一阶段推进终局阶段 8 · AI 智能客服。 [当前进度与下一批](docs/ROADMAP.md#当前阶段与开工入口) · [技术架构](docs/ARCHITECTURE.md#当前有效决策)

## 从这里开始

| 你想做什么 | 打开哪份 |
| --- | --- |
| 准备开工、分派 Agent 或做前后端联调 | [从开工到 MVP 的路线图](docs/ROADMAP.md)。从基线和网点与运力的最小查询开始。 |
| 看当前要审什么、后续怎么拆任务 | [模块设计](docs/MODULES.md)。先核对实体、模块接口和实施依赖。 |
| 了解给谁用、解决什么、各阶段做什么 | [项目手册](docs/PROJECT.md)。 |
| 查技术栈、部署、事务和技术取舍 | [架构设计](docs/ARCHITECTURE.md)。 |
| 查 ER 图、字段、索引和写入约束 | [数据库设计](docs/DATABASE.md)。 |
| 查 API、登录权限、异常日志和测试要求 | [工程规范](docs/ENGINEERING.md)。 |
| 查各模块的任务入口 | [模块规格索引](docs/specs/README.md)，实施顺序见路线图。 |
| 了解 AI 在这个项目里怎样开工和交付 | [AGENTS.md](AGENTS.md)，供 AI 每轮开工时读取。 |

## 本地开工冒烟

需要 Java 21、可运行的 Docker Compose 和支持 Vite 的 Node.js，推荐 Node 24 LTS。首次克隆后建议在根目录执行 `git config core.hooksPath .githooks`，在修改核心规范文档时自动同步顶部目录行号。本机若已将便携工具放进 `.archive/toolchain`，先在各终端从根目录运行 `./scripts/use-local-tools.ps1`，只作用于当前终端。首次从项目根目录复制 `.env.example` 为 `.env`，用本地随机密码替换两处密码占位符。同一实例保留原密码，`.env` 随本机环境保存。

```powershell
docker compose up -d --wait mysql
Set-Location delivery
.\mvnw.cmd '-Dspring-boot.run.profiles=local' spring-boot:run
```

Java 启动时由 Flyway 执行组织表迁移。默认在 `http://127.0.0.1:8080/api/v1/system/health` 查看服务及数据源状态。另开终端，从项目根目录执行以下命令，把 [统一合成样例](fixtures/mvp.json) 中的网点加载进数据库，再启动前端。

```powershell
.\scripts\seed-demo-org.ps1
Set-Location web
npm ci
npm run dev
```

打开 `http://127.0.0.1:5173` 进入员工登录。种子脚本只装载一个样例网点，可重复执行。后端冒烟在 `delivery/` 执行 `./mvnw.cmd test`，前端构建在 `web/` 执行 `npm run build`。

联调配送员位置时，在同一个 Compose 项目运行 `docker compose up -d --wait redis`。并行工作树使用独立 Compose 项目及空闲的 `REDIS_HOST_PORT`。配送员可在本机回环地址或 HTTPS 页面授权浏览器定位，再由本网点调度或操作员按运单查看。普通查件和基础 ETA 在 Redis 离线时仍可使用。

### 实测员工查询权限

使用独立演示库。在工作树根目录的 `.env` 为 MySQL 与 Java 选用空闲端口，为 `MYSQL_DATABASE` 配置独立库名，并设置 `DELIVERY_DEMO_TEMPORARY_PASSWORD` 为自己选定的演示临时密码。用独立 Compose 项目启动 MySQL。Java 同时启用 `local` 和 `identity-demo`，首次启动会装载两个网点、两个驿站、上午班和合成员工账号。再次启动会保留已修改的密码和已存在的样例记录。

```powershell
docker compose -p delivery-identity-demo up -d --wait mysql
Set-Location delivery
.\mvnw.cmd '-Dspring-boot.run.profiles=local,identity-demo' spring-boot:run
```

另开终端，在 `web/` 运行 `npm ci` 和 `npm run dev -- --port 5176`。打开 `http://127.0.0.1:5176`，用 `dispatcher-zhou` 和所设的临时密码登录，按页面要求修改密码。页面默认查北京时间 2026 年 11 月 25 日 08:00，预期在岗为陈立、刘洋。把查询时间改为同日北京时间 `12:00`，点「查当班」，预期为 0 人。

退出后用 `operator-xu` 登录，完成首次改密。页面应能看到江岸的东、西片区。在浏览器同一会话打开 `http://127.0.0.1:5176/api/v1/staff/workers?at=2026-11-25T08:00:00%2B08:00`，预期 HTTP `403`，错误码为 `FORBIDDEN`，响应没有在岗名单。同一地址在 `dispatcher-zhou` 会话中返回 HTTP `200` 和两人名单。对照网点的调度账号 `dispatcher-other` 查同一时间只返回王平。甲、乙驿站站长分别用 `station-leader-a`、`station-leader-b` 登录。

## 你和 AI 怎么分工

1. **规划时**，总管按模块依赖把相关 Ticket 编入一个批次，说明业务目标、基线与验收场景。由你决定有分歧的关键业务规则。
2. **实现时**，模块窗口按依赖逐票开发，先跑出预期失败，再实现、复验并审查实际差异。提交和测试证据写回任务单。
3. **交付时**，总管验收集成版本、创建并合并批次 PR，再同步 `main`。报告附技术要点和代码位置，例如同一票件并发扫码只写入一笔实收时使用的事务和唯一约束。

换一个对话时，在项目根目录打开新对话，可以说「按 AGENTS.md 和 README 接着审当前模块，核对它的接口和前置依赖」。

## 阶段 7 工程治理与本地 JMeter 压测报告

- **验证环境与基线**：Windows 11 + Java 21（Corretto）+ Spring Boot 4.2.0 + MySQL 8.4.13（Docker）+ Redis 7（Docker）+ Apache JMeter 5.6.3（本地 CLI 无界面实压，脚本位于 [perf/jmeter](perf/jmeter/README.md)）；单容器全量测试套件 `./mvnw.cmd verify` **188 项通过（0 失败 / 0 错误 / 0 跳过）**。
- **隔离线程池配置与运行时水位**：`GET /api/v1/staff/governance/metrics` 实测返回三类有界 MDC 透传池及 Sentinel 计数（压测全程队列零积压、`rejectedCount = 0`）：
  - `batchInboundExecutor`：`core=4, max=8, queueCapacity=128`，满载策略 `CallerRunsPolicy`（反压不丢单）；
  - `externalWebhookExecutor`：`core=2, max=4, queueCapacity=256`，满载策略 `AbortPolicy`（快速失败）；
  - `crossLanguageExecutor`：`core=2, max=4, queueCapacity=64`，满载策略 `AbortPolicy`（预留 Stage 8 跨语言调用）。

### 核心链路基准压测（`Threads=20/组, Loops=10, RampUp=5s`）

| 压测链路 | 样本数 | 吞吐量 (QPS) | 平均耗时 (ms) | P95 (ms) | P99 (ms) | 错误率 | 429 / 5xx |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 入库扫码 (`POST /staff/inbound-batches/{id}/receipts`) | 200 | 39.45 | 75.02 | 76 | 945 | 0% | 0 / 0 |
| 收件人查件 (`GET /me/parcels`) | 200 | 40.53 | 17.38 | 22 | 30 | 0% | 0 / 0 |
| 派费台账 (`GET /staff/settlement/ledger`) | 200 | 41.43 | 9.37 | 14 | 22 | 0% | 0 / 0 |
| **全局汇总 (`Total`)** | **600** | **115.38** | **33.92** | **64** | **87** | **0%** | **0 / 0** |

> 基准压测期间 Sentinel 四条资源（`inbound:scan`、`tracking:recipient`、`settlement:query` 各放行 `200` 次）均无误限流或熔断（`blockedCount = 0`、`degradedCount = 0`），全局 `P99 = 87 ms`（远低于 `500 ms` 验收红线）。

### Sentinel 限流突刺压测（`Threads=100, Loops=3, SyncTimer 同步放行`）

| 压测链路 | 样本数 | 吞吐量 (QPS) | 平均耗时 (ms) | P95 (ms) | P99 (ms) | 错误率（含预期 429） | HTTP 429 (`RATE_LIMITED`) | HTTP 5xx |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 派费台账突刺 (`GET /staff/settlement/ledger`) | 300 | 800.00 | 35.83 | 98 | 107 | 0% | **200** | **0** |

> 突刺前/后治理指标快照显示 `settlement:query` 放行 `100` 次（`passedCount: 300 -> 400`）、精准限流 `200` 次（`blockedCount: 200 -> 400`、`degradedCount = 0`），全部 `429` 均返回标准 Problem JSON `code = "RATE_LIMITED"` 且零 `5xx` 异常。
