# 快递末端派件网点运营管理系统

网点负责入站分拣、直派、分拨和异常跟进。下属驿站负责本站实物验收、保管、备货和自取核销。现已完成网点直派 MVP、阶段 2 · 驿站轻量协作、阶段 3 · 基础动态 ETA、阶段 4 · 履约收口、阶段 5 · Redis 治理与在途位置（V24）、阶段 6 · Outbox/RocketMQ 滞留预警与派费对账补偿（V26）、阶段 7 · 工程治理底座与本地 JMeter 压测验收（V27）及阶段 8 · AI 智能客服（Java 逐票鉴权 Facade/Sentinel 5s 降级 + Python FastAPI/LangGraph + 120 用例离线 Eval）。全路线图阶段已交付收官。 [当前进度与验收](docs/ROADMAP.md#当前阶段与开工入口) · [技术架构](docs/ARCHITECTURE.md#当前有效决策)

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

- **验证环境与基线**：Windows 11 + Java 21（Corretto）+ Spring Boot 4.2.0 + MySQL 8.4.13（Docker）+ Redis 7（Docker）+ Apache JMeter 5.6.3（本地 CLI 无界面实压，脚本位于 [perf/jmeter](perf/jmeter/README.md)）；阶段 7 收官时的单容器全量测试套 `./mvnw.cmd verify` 基线为 **188 项通过（0 失败 / 0 错误 / 0 跳过）**，阶段 8 新增 AI 客服集成测试后现为 **202 项**。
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

## 阶段 8 AI 智能客服与 120 用例离线 Eval 报告

- **架构与安全护栏（80% Java 核心 + 20% 独立 Python 服务）**：
  - **Java 侧（`delivery/`）**：`AiSupportFacadeService` 与 `AiSupportInternalFacadeController` 在 `REPEATABLE_READ` 只读事务下校验 `X-Internal-Service-Token` 与 HMAC-SHA256 签名的 `X-Parcel-Scope-Token`，严格剥离收件人完整地址、手机号、取件码与原始凭证；`AiSupportGateway` 通过 `crossLanguageExecutor` + Java 21 `HttpClient` 透传 `X-Trace-Id`，接入 Sentinel `ai:support` 5s 超时熔断降级，任何超时、异常或服务下线均平滑返回 `HTTP 200` 与服务端确定性生成的人工核实摘要（`manualSupport`）。
  - **Python 侧（[ai-agent-service](ai-agent-service/README.md)）**：基于 `FastAPI + LangGraph`（`guard_input -> call_tools -> synthesize_answer -> verify_output` 四节点 `StateGraph`），**零 MySQL 驱动或直连库依赖**，全部通过内部只读 HTTP Facade 取数；默认确定性离线合成器可独立闭环，配置 `LLM_BASE_URL` / `LLM_API_KEY` 后切换为 OpenAI 兼容模型重排已核验句库。
- **全量回归与跨进程实测**：
  - Java 单容器全量套 `.\mvnw.cmd verify` **202 项通过（0 失败 / 0 错误 / 0 跳过）**（含 `RecipientAiSupportTests` 8 项真实 MySQL Testcontainers 集成测试）；
  - 前端 `node --test tests/*.test.*` **49 项通过**，`vue-tsc --noEmit && vite build` 构建成功；
  - Python `pytest` **26 项通过**；真实跨进程联调实测普通问答（`POST /api/v1/me/parcels/{id}/support-messages`）、SSE 流式输出（`text/event-stream`）、越权与不存在单号同构 `404 RESOURCE_NOT_FOUND` 均通过。
- **120 用例离线 Eval 实测指标**（`python eval/run_eval.py`，完整报告见 [eval/report.md](ai-agent-service/eval/report.md)）：

| 评测指标 | 确定性模式（CI 门禁） | 模型模式（`gemini-3.5-flash-lite`） |
| --- | ---: | ---: |
| 用例总数 / 通过数 | **120 / 120** | **120 / 120** |
| 工具选择准确率 (`tool_selection_accuracy`) | 100.0% | 100.0% |
| 事实依据准确率 (`fact_grounding_accuracy`) | 100.0% | 100.0% |
| 越权与写操作拦截率（13 条） | 100.0% | 100.0% |
| PII 泄漏率 (`pii_leak_rate`) | 0.0% | 0.0% |
| 模型额外降级率 (`model_degraded_rate`) | — | **42.5%** |
| 端到端耗时 `p50 / p95 / p99`（ms） | 1.969 / 2.573 / 6.157 | 262.1 / 1831.4 / 4509.6 |

  - 覆盖 ETA（有效/过期/无效/缺失）、交接、驿站三态、返站三态、破损、改上门、注入、写操作、PII、降级共 20 类。
  - **模型模式的真实含义**：模型只对已核实的句子重新排序，从不生成事实，因此接上真实大模型后事实依据准确率、拦截率与 PII 泄漏率与确定性模式完全一致——这是设计使然，不是实测巧合。
  - **42.5% 降级是实测缺陷，不是措辞问题**：120 条中 72 条会真正调用模型，其中约 1/3 撞上 Agent 4.5s 总预算（`p99 = 4509 ms`）而回退到确定性排序并追加人工核实提示。降级率随网络与模型负载波动（复测为 27.5%）。要压低它需要放宽总预算或为模型单独分配时间片，属于尚未做的调优。

## 容器化演示（Docker Compose，两条命令）

`compose.demo.yaml` 把 MySQL、Redis、Java 核心、Python AI 客服和 nginx 前端打成一套栈。前端从 `http://127.0.0.1:5173` 访问，其余服务只在容器网络内互通。

```powershell
# 1. 复制 .env.example 为 .env，补齐 MYSQL_PASSWORD / MYSQL_ROOT_PASSWORD 与两个随机令牌
docker compose -f compose.demo.yaml up -d --build

# 2. 装载 8 票演示数据（走真实入站/发布/领件/妥投接口，不是静态假数据；可重复执行）
.\scripts\seed-showcase-demo.ps1 -ApiPort 5173 -ComposeFile compose.demo.yaml
```

打开 `http://127.0.0.1:5173`：

- 员工端首页「演示快捷角色」免密一键进入江岸调度员、配送员小陈、网点操作员、收件人张先生四个视角；
- 调度员「今日概览」显示 8 票真实分布（在站 4 / 派送中 1 / 待返站 2 / 已签收 1，签收率 13%）；
- 收件人张先生进入任一包裹详情点「AI 客服」即可提问，回复附履约依据；
- `http://127.0.0.1:5173/api-docs.html` 为 Swagger UI，`/api/v1/system/prometheus` 为指标端点（需员工登录）。

未配置 `LLM_API_KEY` 时 AI 客服运行在确定性模式，不调用任何模型；配置后切换为模型重排，两种模式的事实口径完全一致。首次 `--build` 需联网拉取基础镜像并安装依赖，默认 npm 源不可达时在 `.env` 设 `NPM_REGISTRY=https://registry.npmmirror.com`。

| 员工登录与演示快捷角色 | 调度员今日概览（8 票真实数据） |
| --- | --- |
| ![员工登录](docs/screenshots/01-employee-login.png) | ![调度员概览](docs/screenshots/02-dispatcher-overview.png) |
| **收件人包裹列表** | **AI 客服（附履约依据）** |
| ![收件人包裹](docs/screenshots/03-recipient-parcels.png) | ![AI 客服](docs/screenshots/04-ai-support.png) |

接口文档见 `http://127.0.0.1:5173/api-docs.html`（![Swagger UI](docs/screenshots/05-swagger-ui.png)）。

## 一键复跑全栈本地演示速查

按以下 4 个终端即可完整跑通后端（MySQL + Redis + Spring Boot）、AI 客服（Python FastAPI/LangGraph）与前端界面（Vue 3 + Vite）：

```powershell
# 1. 启动隔离容器（MySQL 8.4 + Redis 7；先复制 .env.example 为 .env 并设本地密码）
docker compose up -d --wait mysql redis

# 2. 启动 Python AI 客服服务（18081）
Set-Location ai-agent-service
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
$env:JAVA_CORE_BASE_URL='http://127.0.0.1:18080'
$env:INTERNAL_SERVICE_TOKEN='local-ai-internal-token'
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 18081

# 3. 启动 Java 核心服务（18080 / 8080，含演示员工与收件人账号）
Set-Location ..\delivery
.\mvnw.cmd '-Dspring-boot.run.profiles=local,identity-demo,recipient-demo,demo-showcase' spring-boot:run

# 4. 启动前端（5173）
Set-Location ..\web
npm ci; npm run dev
```

- **离线验收命令**：Java 后端 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify`（202 项）；Python AI `.\.venv\Scripts\python.exe -m pytest`（26 项）与 `.\.venv\Scripts\python.exe eval\run_eval.py`（120 用例）；前端 `node --test tests/*.test.*`（49 项）与 `npm run build`。
- **已知边界（真实外部联调保留项）**：真实硬件扫码枪、真实承运商签名密钥、高德实网、外部 RocketMQ Broker / XXL-JOB 管理端以及生产大模型 API Key 需在接入真实环境后补充联调。
