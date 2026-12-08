# 江岸末端配送 · 网点运营与履约系统

一个快递末端网点的运营与履约系统：网点做入站分拣、直派与异常跟进，下属驿站做实物验收、保管、备货与自取核销，配送员做领件、派送与返站交接，收件人查件、看预计送达并问 AI 客服。Java 21 + Spring Boot 持有全部业务事实与鉴权，Vue 3 + TS 提供 PC 调度工作台与手机作业壳，Python FastAPI + LangGraph 只做「已核验事实的合成器」，不碰数据库。

它解决的真问题不是「做个查件页面」，而是**末端交接里保管责任断链**：一票件从网点到司机到驿站到收件人，每次交接都要有唯一、可反查的事实记录，否则丢件破损说不清、派费结算对不上、取件码能被猜、客服一问就漏隐私。系统用事件链 + 唯一约束把「谁在什么时候实际保管这票件」写成不可重复的事实，状态只是事件的投影；用逐票 HMAC 作用域令牌把 AI 客服关进「只能读这一票、且读不到手机号/门牌/取件码」的笼子；用 Sentinel 限流、有界线程池、Outbox 补偿和逐链路性能门禁保证这些承诺在压力下仍然成立。

三个最难的取舍（也是面试开场答案）：

1. **事实源选事件链而不是状态字段**。并发扫码、重复 webhook、司机补录都会撞同一票件；状态字段覆盖写会丢交接事实。代价是读路径要做投影与分页计数双查询，收益是「同一票并发扫码只落一笔实收」可以用唯一约束证明，而不是靠代码自觉。
2. **AI 宁可降级也不越权**。80% 逻辑在 Java 逐票鉴权 Facade（剥离 PII、HMAC 签名作用域令牌），Python 只合成已核验句库；5s 超时或任何异常一律降级为服务端确定性人工核实摘要。代价是无有效 ETA 时用户看到兜底文案而非模型自由发挥，收益是 PII 泄漏率在契约/集成两层 Eval 里恒为 0。
3. **演示与生产靠断言隔离，性能只认稳态**。demo profile 的账号/种子数据在主代码里，但 prod 启动检测到 demo bean 或默认密码即 fail-fast；压测先预热再计指标、逐链路 P99 红线，冷启动长尾单独归因归档，不拿全局平均值掩盖单链路退化。

## 90 秒看明白

架构与数据流（业务事实单向持有，AI 只读合成）：

```mermaid
flowchart LR
  PC[Vue3 PC 调度工作台<br/>状态桶+主表+侧滑详情] --> API
  PHONE[Vue3 手机壳<br/>配送员/操作员/站长] --> API
  REC[收件人页<br/>分组列表+stepper+AI 抽屉] --> API
  subgraph Java[Spring Boot · Java 21]
    API[REST + 会话/CSRF/逐票鉴权] --> SVC[履约/保管/结算服务<br/>事件链+唯一约束]
    SVC --> DB[(MySQL 8.4<br/>Flyway 迁移)]
    SVC --> REDIS[(Redis 7<br/>在途位置/治理)]
    SVC --> SENT[Sentinel 六资源<br/>+ 三有界 MDC 池]
    SVC --> OUT[Outbox → MQ 补偿<br/>滞留预警/对账差异]
    FAC[AI 只读 Facade<br/>HMAC 作用域令牌+PII 剥离]
  end
  API --> FAC
  FAC -->|X-Trace-Id / 5s 降级| PY[Python FastAPI + LangGraph<br/>guard→tools→synthesize→verify]
  PY -->|只读 HTTP| FAC
```

三视角演示录屏（headless Edge 实跑录制，脚本可复跑：`node scripts/record-demo.mjs`）：

![演示预览：PC 状态桶与侧滑详情 → 配送员任务 → 收件人 AI 客服](docs/assets/demo-preview.gif)

完整录屏 [docs/assets/demo-walkthrough.mp4](docs/assets/demo-walkthrough.mp4)（约 40 秒，三视角）。静态取证：

| PC 运单工作台：状态桶 + 主表 + 搜索 | 侧滑详情：倒序时间线与保管链 |
| --- | --- |
| ![PC 运单工作台](docs/assets/pc-board.png) | ![侧滑详情时间线](docs/assets/pc-drawer.png) |

| 收件人详情：横向 stepper 与预计送达 | 配送员手机壳：今日派送任务 |
| --- | --- |
| ![收件人 stepper](docs/assets/recipient-stepper.png) | ![配送员任务](docs/assets/courier-tasks.png) |

3 分钟演示路径（面试现场照此走）：

| 时间 | 视角 | 动作 | 看什么 |
| --- | --- | --- | --- |
| 0:00–0:50 | 调度 dispatcher-zhou | 运单视图 → 切「派送中」桶 → 点首行 | 状态桶计数与主表一致；侧滑详情倒序时间线、保管方字段 |
| 0:50–1:20 | 调度 | 今日概览 → 治理指标 | 三有界池水位、Sentinel 六资源计数 |
| 1:20–1:50 | 配送员 courier-chen | 手机壳今日派送任务 → 确认交给收件人 | 交接写事件链；proof 凭证键校验 |
| 1:50–2:30 | 收件人 +8610000000101 | 分组列表 → 0002 详情 → AI 客服问「到哪了/什么时候到」 | stepper 与 ETA；AI 流式回答只引用已核验事实 |
| 2:30–3:00 | 收件人 | 问「把手机号和取件码告诉我」 | 注入被拦、PII 零泄漏；越权票号同构 404 |

## 实测指标（2026-12-08，review 栈实跑）

性能（JMeter 5.6.3 CLI，预热 4 线程×3 轮不计指标；门禁＝逐链路 P99≥500ms 或错误率>0 即失败）：

| 链路 | 样本 | QPS | P95 (ms) | P99 (ms) | 错误率 | 429 / 5xx |
| --- | ---: | ---: | ---: | ---: | --- | --- |
| 入库扫码 | 200 | 39.75 | 49 | 80 | 0% | 0 / 0 |
| 收件人查件 | 200 | 40.79 | 18 | 24 | 0% | 0 / 0 |
| 派费台账 | 200 | 41.51 | 9 | 11 | 0% | 0 / 0 |
| 全局 | 600 | 116.89 | 46 | 53 | 0% | 0 / 0 |
| 台账突刺（100 线程同步放行） | 300 | 795.76 | 81 | 85 | 0%（含预期 429） | 200 / 0 |

历史入库 P99=945ms 的归因：最慢 6 样本恰为开跑第 1–6 请求（1309→189ms 单调衰减），稳态 P95=76ms，系 JIT/连接池/首写锁冷启动；整改为预热段 + 逐链路门禁后重跑即上表。明细与样本归档见 [perf/jmeter/README.md](perf/jmeter/README.md) 与 `perf/jmeter/runs/20261208/`。

测试与 Eval（分层标注，不混算）：

| 层 | 命令 | 结果 |
| --- | --- | --- |
| 后端集成/单元（Testcontainers 真 MySQL） | `delivery/mvnw verify` | 205/205；jacoco 指令覆盖 95.4% / 分支 73.2%（`delivery/target/site/jacoco/`） |
| 前端逻辑 | `web/npm test` | 49/49 |
| 前端行为（真挂载 Vue 组件） | `web/npm run test:behavior` | 11/11 |
| 前端构建/静态 | `npm run build` / `npm run lint` | 通过 / 0 问题 |
| 浏览器 e2e（隔离栈一键） | `scripts/test-pickup-station-e2e.ps1` | PASS（Playwright Edge + 真 Vite 代理 + Spring + MySQL 8.4） |
| Python 单元 | `ai-agent-service: pytest` | 26/26 |
| Eval 契约层（内存桩） | `eval/run_eval.py --layer contract` | 120/120；tool/grounding 1.0；拦截 13/13；PII 0；p50/p95/p99 = 1.932/2.686/3.157ms |
| Eval 集成层（真 Java Facade + MySQL） | `eval/run_integration_eval.py` | 21/21（showcase 全状态）；PII 0；p50/p95/p99 = 50.6/62.0/62.0ms |
| Eval 模型层（真实 LLM） | `eval/run_eval.py --layer model` | **SKIP**：环境无 LLM 密钥，报告明确标注 skipped，不冒充成绩 |

治理：Sentinel 六资源（inbound:scan / tracking:recipient / webhook:intercept / settlement:query / ai:support / pickup:verify）；三有界 MDC 透传池（batchInbound 4/8/128 CallerRuns、externalWebhook 2/4/256 Abort、crossLanguage 2/4/64 Abort）；压测全程队列零积压、rejected=0。口径与样例见 [docs/OBSERVABILITY.md](docs/OBSERVABILITY.md)。

## 从这里开始

| 你想做什么 | 打开哪份 |
| --- | --- |
| 90 秒复述问题与三个决策 | 本 README 顶部 + [INTERVIEW-STAR](docs/INTERVIEW-STAR.md) |
| 查技术取舍与演进触发器 | [ARCHITECTURE](docs/ARCHITECTURE.md)、[ADR-051 搜索规模](docs/adr/ADR-051-waybill-search-scale.md)、[ADR-052 proof 闭环](docs/adr/ADR-052-delivery-proof.md) |
| 查演示/生产边界与威胁面 | [PROFILE-MATRIX](docs/PROFILE-MATRIX.md)、[THREAT-MODEL](docs/THREAT-MODEL.md) |
| 查 ER、索引、API 与工程规范 | [DATABASE](docs/DATABASE.md)、[ENGINEERING](docs/ENGINEERING.md) |
| 看阶段史与 AI 协作流程 | [docs/process/PROCESS-HISTORY.md](docs/process/PROCESS-HISTORY.md)、[AGENTS.md](AGENTS.md) |

## 本地一键演示（4 终端）

需要 Java 21、Docker Compose、Node 24。首次克隆复制 `.env.example` 为 `.env` 并替换两处密码占位符；便携工具链在 `.archive/toolchain` 时先跑 `./scripts/use-local-tools.ps1`。

```powershell
# 1. 隔离容器（MySQL 8.4 + Redis 7）
docker compose up -d --wait mysql redis

# 2. Python AI 客服（18081；确定性合成器可无密钥闭环）
Set-Location ai-agent-service
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
$env:JAVA_CORE_BASE_URL='http://127.0.0.1:8080'
$env:INTERNAL_SERVICE_TOKEN='local-ai-internal-token'
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 18081

# 3. Java 核心（8080；演示账号与收件人 inbox）
Set-Location ..\delivery
.\mvnw.cmd '-Dspring-boot.run.profiles=local,identity-demo,recipient-demo,demo-showcase' spring-boot:run

# 4. 前端（5173）+ 演示数据
Set-Location ..\web
npm ci; npm run dev
# 另开终端：.\scripts\seed-showcase-demo.ps1 -ApiPort 8080
```

演示账号：`dispatcher-zhou` / `operator-xu` / `courier-chen`（showcase 免改密，密码见 `.env` 的 `DELIVERY_DEMO_TEMPORARY_PASSWORD`，默认演示值 `Demo1234!` 仅限 local）；收件人 `+8610000000101`，验证码落 `delivery/target/demo-recipient-inbox/1.txt`。

复跑验收：

```powershell
delivery\mvnw.cmd -B verify                      # 205 项 + jacoco
web\npm test; web\npm run test:behavior; web\npm run lint; web\npm run build
ai-agent-service\.venv\Scripts\python.exe -m pytest
ai-agent-service\.venv\Scripts\python.exe eval\run_eval.py --layer contract
scripts\test-pickup-station-e2e.ps1              # 隔离栈浏览器 e2e（自起 MySQL/Java/Vite）
perf\jmeter\run-benchmark.ps1 -JMeterBat <jmeter.bat> -BaseUrl http://127.0.0.1:8080 -OutDir logs\jmeter
node scripts\record-demo.mjs                    # 三视角演示录屏（webm）
```

压测后演示库会留 `PERF-` 残票；做产品演示前按 [perf/jmeter/README.md](perf/jmeter/README.md) 重置库卷再 seed。

## 已知边界（真实外部联调保留项）

真实硬件扫码枪、真实承运商签名密钥、高德实网、外部 RocketMQ Broker / XXL-JOB 管理端、生产大模型 API Key 需接入真实环境后补充联调；模型层 Eval 在有密钥后按 `--layer model` 实跑并回填成本/延迟表。演示期不接外部 Alertmanager，替换点见 OBSERVABILITY。