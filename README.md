# 快递末端派件网点运营管理系统

面向快递末端网点的调度员、配送员和收货操作员，覆盖入站分拣、派送、驿站交接与异常跟进，收件人可查件和询问客服。投递失败后，包裹仍由配送员保管。网点操作员扫码确认实际收回，系统才转移保管并更新调度待办、配送趟次和收件人轨迹。

## 现场演示一批新货到站和签收

准备 PowerShell 7.4+ 和 Docker Compose。在仓库根目录用独立项目启动现场模式，首次构建需要联网。此命令只初始化账号、网点、片区、运力和规则，不执行历史运单脚本。重启保留已有数据，下一批请重新接收预报。

```powershell
pwsh -File scripts/demo.ps1 -SetupOnly -ProjectName delivery-interview-live -EnvFile .env.demo-live -WebPort 5579
```

打开 [员工端](http://127.0.0.1:5579) 和 [收件人端](http://127.0.0.1:5579/recipient.html)。各岗位使用独立浏览器会话或退出后切换，员工密码取自本机 `.env.demo-live` 的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`。多个普通标签页共享登录态。

1. 调度员在「入站批次」点击「接收新预报（3 票）」，记下新批号和三张运单。三票上门约定来自合成上游，实收和签收均为零。
2. 操作员刷新批次并选中该批，点击「开始扫码」。按第一、第二、第一、第三票的顺序扫码。重扫不会多计件。退出扫码，在「补分与返站」刷新待分区，核对第三票后补分到东片区。当天在岗的固定配送员获得领件授权。
3. 配送员小陈开始领件扫码，逐票输入运单号回车。调度刷新可见三票派送中。先签两票，然后尝试「结束今日派送」，查看未结提示。最后一票选择家人代收并确认，再结束派送。
4. 调度员刷新后确认本批签收 3/3，点击「逐票追溯」。收件人以张先生登录，打开第三票核对交付方式和时间。在结算页按运单核对每票派费，操作员页面只统计有效分拣件数。两者均不代表实发工资。

现场模式仅在演示组合配置启用，生产环境拒绝加载演示配置。凭证原件可选用服务端私有只读目录 `delivery.proof-root`，按 `<parcelId>/<相对对象键>` 存放。原件存在时归属收件人可下载，缺少原件时仅显示已登记。上传和对象存储服务未包含在演示中。

自动验收使用独立的离线演示环境和已安装的 Playwright。设置 `LIVE_PROJECT`、`LIVE_ENV` 为上面的项目名和文件名，可用 `LIVE_PLAYWRIGHT` 指向 Playwright 的 `index.mjs`，用 `LIVE_CHANNEL=msedge` 指定浏览器。在仓库根目录执行 `node web/tests/live-batch.e2e.mjs`，会实际创建两批合成运单，截图保存在 `logs/live-batch-screens/`。同一手机号重新申请验证码需间隔一分钟。

## 可选回放一票返站

以下历史场景使用独立的 Compose 项目、端口和数据卷，包含已产生的交接和派费样例。

安装 PowerShell 7.4+ 和支持 `up --wait` 的 Docker Compose，在仓库根目录运行。首次构建需联网拉取镜像和依赖。

```powershell
pwsh -File scripts/demo.ps1
```

打开 [127.0.0.1:5517](http://127.0.0.1:5517)。员工选择登录页的演示角色，手输脚本生成的 `.env.demo` 中的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`。用独立浏览器会话切换角色，或退出后再登录。

1. **配送员小陈**打开本趟，查看联系不上、已登记失败的 `000726080003`。点击「结束今日派送」，系统提示仍有待处理运单。也可用同趟仍在途的 `000726080002` 实际登记一次投递失败。
2. **江岸调度员**在「调度概览」打开待返站运单。**网点操作员**进入「返站收回」，扫入或手输 `000726080003` 并确认。
3. 刷新调度概览，待返站少一票。**收件人张先生**在收件人入口通过演示验证码登录，打开同一运单，核对网点收回记录并询问「这票现在由谁保管？」。本趟其余未结件也完成处置后，配送员即可关趟。

演示使用合成账号、运单、地址、验证码和凭证。客服默认按真实履约事实合成规则答案，无需个人模型密钥。 [复验与恢复](#容器化演示) · [当前进度与验收](docs/ROADMAP.md#当前阶段与开工入口) · [技术架构](docs/ARCHITECTURE.md#当前有效决策)

### 浏览器实测截图

| 调度待办与配送失败 | 网点收回与收件人客服 | 结算冲正 |
| --- | --- | --- |
| [调度待返站](docs/screenshots/11-return-dispatch.png) · [配送员待返站](docs/screenshots/12-return-courier.png) | [网点扫码收回](docs/screenshots/13-return-received.png) · [收回后客服答复](docs/screenshots/14-return-support.png) | [冲正及原流水](docs/screenshots/15-settlement-reversal.png) |

## 从这里开始

| 你想做什么 | 打开哪份 |
| --- | --- |
| 准备开工、分派 Agent 或做前后端联调 | [从开工到 MVP 的路线图](docs/ROADMAP.md)。从基线和网点与运力的最小查询开始。 |
| 看当前要审什么、后续怎么拆任务 | [模块设计](docs/MODULES.md)。先核对实体、模块接口和实施依赖。 |
| 了解给谁用、解决什么、各阶段做什么 | [项目手册](docs/PROJECT.md)。 |
| 查技术栈、部署、事务和技术取舍 | [架构设计](docs/ARCHITECTURE.md)。 |
| 查 ER 图、字段、索引和写入约束 | [数据库设计](docs/DATABASE.md)。 |
| 查 API、登录权限、异常日志和测试要求 | [工程规范](docs/ENGINEERING.md)。 |
| 看 6 场景实测并发、缓存对照与故障恢复数据 | [并发与性能对照实验报告](docs/PERFORMANCE_EXPERIMENTS.md)（`.\perf\run-experiments.ps1` 一键复现）。 |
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

## 阶段 8 AI 智能客服与历史离线 Eval 报告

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
  - 模型只排序已核实的句子。表中的事实与护栏指标来自固定断言，排序是否改善阅读效果需要单独评估。
  - 上表保留 Stage 8 历史口径。历史报告中的 42.5% 是按全部问题计算的额外降级率，当时未按原因拆分。
  - 当前 120 条回归中的 12 条交接题使用 Java HTTP 集成测试采集的 DTO；同义问题与关键事实断言沿用原集。默认评测只跑规则合成。模型仅在多句时尝试排序，有独立子预算，测量需显式开启并写入新目录。模型失败时保留规则答案。排序效果的人工盲评仍待完成。 [客服契约与评测复跑](ai-agent-service/README.md#验证)

## 容器化演示

从仓库根目录执行已启动场景检查，或复跑 CI 使用的独立冒烟。

```powershell
pwsh -File scripts/demo.ps1 -Action Check
pwsh -File scripts/demo.ps1 -Action Smoke -WebPort 5533
```

脚本首次生成独立的 `.env.demo`、随机凭据、MySQL 库和数据卷。同一配置可重复运行。Compose 项目为 `delivery-interview-a`，MySQL、Redis、Java 和 Python 仅在容器网络内开放，Web 默认监听 [127.0.0.1:5517](http://127.0.0.1:5517)。首次装载前可加 `-SetupOnly` 检查五个服务的健康状态。Web 端口冲突时，初次运行可指定 `-WebPort 5527`，已有配置可编辑其中的 `WEB_HOST_PORT` 后重跑。

冒烟使用随机项目名、临时随机配置和空 MySQL 卷，等待五个服务健康，经 nginx 校验员工登录与造数、收件人 OTP 登录、查件和规则客服。使用空闲端口，结束后自动清理本次项目。CI 失败时可下载 `compose-smoke-diagnostics`，其中记录步骤、HTTP 状态和脱敏后的服务日志分类。

浏览器复验时，记录操作员扫码前后的调度待办数、收件人轨迹，以及关趟被拦截时提示的未结运单。Compose 冒烟的查件样例为已签收的 `000726080001`。其结果记录在 CI 或本机冒烟日志，返站操作以对应批次的浏览器与数据库验收记录为准。

- 在员工登录页选择江岸调度员、配送员小陈或网点操作员，再手输 `.env.demo` 中的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`。数据库中的账号密码保留在对应场景里。初始化后请保留配置文件。已有账号凭据不匹配时，使用原配置或建立新场景。
- 在收件人页以张先生和李女士分别登录。并行演示使用普通窗口和无痕窗口。可查看张先生的 `000726080001` 签收记录，点击「查看签收凭证」打开合成样例，再从本票详情发起 AI 客服问答。默认使用规则客服，首次启动无需模型密钥。启用可选模型时，在专用配置文件同时填写 `LLM_API_KEY` 和 `LLM_MODEL`，按需配置 `LLM_PROXY`。
- 状态检查逐票核对入站、有效实收、约定、草案和履约事件。001 已签收，002 在途，003 和 004 待返站，005 和 006 已发布待领，007 和 008 留在草案。路由、入站、实收、发布、领件、妥投和失败登记走真实业务 API。上门约定与签收样例链接由种子脚本写入合成库。北京时间跨日会创建当天的演示班次，前一天的待领授权按原规则过期，重跑保留已发生的操作。
- 若要演示结算，装载运单后运行 `pwsh -File scripts/seed-settlement-demo.ps1 -EnvFile .env.demo`。脚本通过现有结算入口为 001 计提派费，为 007 追加合成扣减和申诉冲正。调度员可在「运单」中打开任意一票并选「结算流水」核对金额和原流水 ID，在「结算与冲正」查看筛选汇总及对账差异。返站和隔离待办从调度概览进入对应运单列表。 [调度概览截图](docs/screenshots/02-dispatcher-overview.png)
- 演示 Swagger 入口为 [API 文档](http://127.0.0.1:5517/api-docs.html)。`/api/v1/system/metrics` 和 `/api/v1/system/prometheus` 需要网点调度员会话。

如需一起复验派费，在演示场景已装载后运行以下命令，再用调度员账号进入「结算与冲正」，查询 `000726080007` 的扣减和冲正。将配置文件名和端口替换为当前场景使用的值。

```powershell
$credentialLine = Select-String -LiteralPath .env.demo -Pattern '^DELIVERY_DEMO_TEMPORARY_PASSWORD='
$demoPassword = ($credentialLine.Line -split '=', 2)[1]
& ./scripts/seed-settlement-demo.ps1 -ApiPort 5517 -DemoPassword $demoPassword
Remove-Variable credentialLine, demoPassword
```

造数中断时先运行 `-Action Check` 查看逐票状态。已有部分装载的场景会停止写入，可用以下命令创建一个新的隔离库和卷。命令会显示切换目标和保留的旧卷，也会输出接续使用的新配置文件名。

```powershell
pwsh -File scripts/demo.ps1 -Action Reset -EnvFile .env.demo
# 将下例换成上条命令输出的文件名
pwsh -File scripts/demo.ps1 -Action Check -EnvFile .env.demo-<场景ID>
```

切换回旧数据前先用当前场景的 `--env-file` 执行 `docker compose -p delivery-interview-a -f compose.demo.yaml down`，再对旧配置运行 `-Action Up -EnvFile <旧配置文件>`。保留两份配置与两个数据卷。Windows PowerShell 5.1 用户可从已安装的 PowerShell 7 运行上述 `pwsh` 命令。

## 本机源码联调

完整合成场景使用上面的 Compose 演示。源码联调可沿用「本地开工冒烟」的 Java 和 Vite 命令。需要运行 Python 客服时，向 Java 和 Python 提供同一随机 `INTERNAL_SERVICE_TOKEN`，向 Java 提供另一独立随机 `AI_SUPPORT_SCOPE_SECRET`，再设置 `AI_SUPPORT_ENABLED=true`。两个凭据均至少 32 字符。Python 启动命令和可选模型配置见 [AI 客服说明](ai-agent-service/README.md)。

- **离线验收命令**：Java 后端 `.\mvnw.cmd -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1' verify`，Linux CI 使用同仓库的 `bash ./mvnw`；Python AI `python -m pytest` 与 `python eval/run_eval.py --mode offline`；前端 `node --test tests/*.test.*` 与 `npm run build`。测试数量以当次报告为准。 [CI 工作流](.github/workflows/ci.yml)
- **已知边界（真实外部联调保留项）**：真实硬件扫码枪、真实承运商签名密钥、高德实网、外部 RocketMQ Broker / XXL-JOB 管理端以及生产大模型 API Key 需在接入真实环境后补充联调。
