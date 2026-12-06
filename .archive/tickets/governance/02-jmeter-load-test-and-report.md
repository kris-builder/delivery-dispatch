# 02 JMeter 压测脚本、本地实压编排与 README 性能监控报告

**所属 Spec** `ROADMAP Stage 7`（关联：`../../docs/ROADMAP.md`、`../../docs/ENGINEERING.md`）

**状态** `merged`（PR #32 · Merge Commit `a67237d802636b618bcf440ebfb1f10f606cf47c`）

**前置依赖 / Worktree** `main` 基线（文件隔离于 `perf/jmeter/`，与 `S7-01` 零重叠；实压验收依赖 `S7-01` 提供的 `/api/v1/staff/governance/metrics` 与 Sentinel 限流配置）

## 必读范围（精准指针）

- **全局规则与活记忆**：`AGENTS.md`、`tickets/STATE.md`
- **接口与安全契约**：`delivery/src/main/java/org/example/delivery/identity/EmployeeSecurity.java`（登录、CSRF Cookie/Header、Session 机制）
- **核心压测接口定义**：
  - `delivery/src/main/java/org/example/delivery/fulfillment/InboundController.java`（`POST /api/v1/staff/inbound-batches`、`POST /api/v1/staff/inbound-batches/{batchId}/receipts`）
  - `delivery/src/main/java/org/example/delivery/tracking/RecipientTrackingController.java`（`GET /api/v1/me/parcels`）
  - `delivery/src/main/java/org/example/delivery/settlement/SettlementController.java`（`GET /api/v1/staff/settlement/ledger`、`GET /api/v1/staff/settlement/summary`）
- **演示初始化脚本与样例**：`fixtures/mvp.json`、`scripts/seed-showcase-demo.ps1`

## 业务结果

交付可在本地 Apache JMeter（Windows CLI 无界面 `-n` 模式）直接复跑的标准压测资产与监控采集脚本，验证 S7-01 线程池隔离、TraceID 与 Sentinel 限流在真实并发下的行为：

1. **标准 `.jmx` 压测脚本（`perf/jmeter/`，纯 Apache JMeter 5.6 标准组件，禁用第三方插件）**：
   - `perf/jmeter/delivery-core-benchmark.jmx`：
     - User Defined Variables 全部参数化：`HOST`（默认 `127.0.0.1`）、`PORT`（默认 `8080`）、`THREADS`（默认 `20`）、`RAMP_UP`（默认 `5`）、`LOOPS`（默认 `10`）、`STAFF_USER` / `STAFF_PASSWORD` / `RECIPIENT_PHONE` / `RECIPIENT_OTP` 等占位参数（严禁硬编码真实密码或密钥）。
     - 使用 `CookieManager` + `HeaderManager` 注入唯一 `X-Trace-Id`（如 `${__UUID()}`）；登录前先 `GET /api/v1/auth/csrf` 提取 CSRF Token 放入 `X-CSRF-TOKEN` 请求头；`setUp Thread Group`（或脚本前置准备）先调用 `POST /api/v1/staff/inbound-batches` 导入本次压测所需的合成运单清单并提取 `batchId`，再为 `POST /api/v1/staff/inbound-batches/${batchId}/receipts` 生成唯一 `Idempotency-Key` 与清单内合成运单号（避免因未入清单返回 404 导致假失败）。
     - 覆盖 3 个线程组 / 核心采样链路：
       1. 网点入库扫码写链路（`POST /api/v1/staff/inbound-batches/{batchId}/receipts`）；
       2. 收件人本人查件读链路（`GET /api/v1/me/parcels`）；
       3. 派费不可变台账查询链路（`GET /api/v1/staff/settlement/ledger`）。
   - `perf/jmeter/delivery-rate-limit-verify.jmx`：
     - 高并发短时突刺线程组，专门验证高 QPS 下正确触发 Sentinel `429 RATE_LIMITED`（允许响应码 200 与 429 并断言 429 存在且无 5xx 崩溃）。

2. **本地一键实压与指标采集脚本（`perf/jmeter/run-benchmark.ps1`）**：
   - 兼容 Windows PowerShell 5.1，接收 `-JMeterBat`（默认自动探测 `PATH` 中 `jmeter.bat` / `jmeter`）、`-BaseUrl`、`-Threads`、`-Loops`、`-OutDir`（输出至临时/日志目录，不污染仓库）。
   - 压测前后各拉取一次 `GET /api/v1/staff/governance/metrics` 快照（保存 JSON），通过 JMeter `-n -t ... -l result.jtl -e -o report` 生成 `.jtl` 与 HTML 报告。
   - 解析 `.jtl` 汇总并打印三项接口各自与全局的：`TotalSamples`、`Throughput (QPS)`、`Avg (ms)`、`P95 (ms)`、`P99 (ms)`、`ErrorRate (%)`、`Http429Count`、`Http5xxCount`。

3. **压测说明文档（`perf/jmeter/README.md`）**：
   - 说明本地环境准备、合成数据初始化、`.jmx` 参数说明及如何用 `run-benchmark.ps1` 分别跑「常规基线压测」与「429 限流突刺压测」。
   - **真实数据铁律**：严禁编造虚构 QPS/P99 数值写入文档；本票开发阶段完成脚本静态校验与格式自检即可，**真实压测报告表将在合入 S7-01 后由协调者与用户共同在本地实压（节点四）跑出真实数据并回填根目录 `README.md`**。

4. **禁止改动文件清单**：
   - 禁止修改 `delivery/` 下任何 Java 源码、`pom.xml`、`application.yaml` 或 Flyway 迁移；
   - 禁止修改 `web/` 下任何前端文件；
   - 禁止在脚本或文档中硬编码真实口令/密钥或提交超过 1MB 的压测二进制结果文件。

## 验收场景

- [x] **JMX XML 合法性与无插件约束**：`delivery-core-benchmark.jmx` 与 `delivery-rate-limit-verify.jmx` 为合法 UTF-8 XML（可用 XML 解析器校验），覆盖 `inbound`、`tracking`、`settlement` 三条链路，且仅使用 Apache JMeter 标准 Sampler/Extractor/HeaderManager/CookieManager，无第三方插件类引用。
- [x] **PowerShell 5.1 语法与逻辑自检**：`perf/jmeter/run-benchmark.ps1` 通过 PowerShell AST 语法检查，具备登录/CSRF 处理、参数化传参、`.jtl` P95/P99/QPS/429/5xx 解析逻辑及 `/api/v1/staff/governance/metrics` 对比输出。
- [x] **本地实压红线（节点四批内联调验收）**：合入 S7-01 启动本地服务并使用用户本地 JMeter 实压后：常规基准压测满足 `ErrorRate == 0%` 与 `P99 < 500ms`；限流突刺压测观测到真实 `429 RATE_LIMITED` 与 `/api/v1/staff/governance/metrics` 中 `blockedCount > 0`，零 `5xx`，实测数据回填根目录 `README.md`。

## 验收记录

- **Source Branch / Source Commit**：`codex/s7-02` / `30d5e67818d185bf914353a99a0a74f3409213ac`（基线 `d968207`）
- **Changed Files**：`perf/jmeter/delivery-core-benchmark.jmx`、`perf/jmeter/delivery-rate-limit-verify.jmx`、`perf/jmeter/run-benchmark.ps1`、`perf/jmeter/README.md` 及本票。
- **Tests / Test Results（开发自检）**：
  - Windows PowerShell 5.1 使用严格 UTF-8 解码、`[xml]` 解析及组件/GUI 类型白名单检查两份 JMX，通过，退出码 0。
  - Windows PowerShell 5.1.26100.9818 使用 `[System.Management.Automation.Language.Parser]::ParseFile` 检查运行脚本，AST 无错误，退出码 0。
  - 在 Windows PowerShell 5.1 用合成样本调用实际汇总函数，校验 QPS、均值、P95/P99、错误率及 429/5xx 计数，通过，退出码 0。
  - `git diff --name-only HEAD` 和 `git diff --check HEAD` 校验交付范围及空白，通过，退出码 0。未修改 `delivery/` 或 `web/`。
- **Unverified Items / Blockers**：JMeter 运行、真实 HTTP/落库、治理快照计数变化、基准阈值和限流突刺由 S7-01 集成后在节点四实压验证。开发自检无阻塞。

## Review 发现

- **审查者与基线**：`antigravity / gemini-4-hydrogen`（只读审查 `d968207..66de644`）。
- **有效发现**：无静态审查缺陷；实压前与实压中由协调者定位并修复 2 项真实集成问题：① 拆分操作员 `OPERATOR_USER` (`operator-xu`) 会话负责入库扫码、调度员 `STAFF_USER` (`dispatcher-zhou`) 负责清单导入与派费查询；② 修复 `run-benchmark.ps1` 单元素数组在 PowerShell 5.1 StrictMode 下 `.Count` 解包报错。
- **复审结论**：`PASS WITH MERGE CHECKLIST` → 节点四本地 Apache JMeter 5.6.3 实压通过，报告已写入根目录 `README.md`。
- **Integration Branch / Integration Tests**：`codex/stage7-batch`；Core 基准 `600` 样本 `115.38 QPS`、`P99 = 87 ms`、`ErrorRate = 0%`；RateLimit 突刺 `300` 样本 `800 QPS`、`200 x HTTP 429 RATE_LIMITED`、`0 x 5xx`。

## 交接摘要 (UTF-8)

- **目标与基线**：基于 `main`（`V26`）在 `perf/jmeter/` 下交付纯标准 `.jmx` 脚本、PowerShell 5.1 压测采集编排与运行文档，与 `S7-01` 并行开发零冲突。
- **本轮约束**：不得触碰 `delivery/` 与 `web/`；不得编造任何假压测数据；必须确保参数化占位符、CSRF 处理与幂等键生成正确。
- **下一步**：待 `S7-01` 与本票共同合入集成验证分支后，在本地启动服务并用用户本地 JMeter 实压出数写入根目录 `README.md`。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。项目演示 OTP 在每次挑战时随机生成，本地实压通过 `RECIPIENT_OTP_FILE` 读取本次挑战写入的验证码，保留 `RECIPIENT_OTP` 占位参数。突刺选择受保护的派费台账读链路，三个基准业务组各自使用配置的线程数和循环数。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：节点四实压通过后将压测基线表、Sentinel 阈值及线程池监控数据写入根目录 `README.md`。
