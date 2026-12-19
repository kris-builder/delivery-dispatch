# A 演示环境隔离与复现

**所属 Spec** [identity/0002-recipient-accounts-and-access.md](../../../docs/specs/identity/0002-recipient-accounts-and-access.md)

**状态** `batch-verified`

**前置依赖 / Worktree** 最新 main。与 B 并行。A 负责 Compose、Java 演示身份及前端登录，B 负责 Python 模型配置和客服。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 A 节为完整验收条件。

## 业务结果

独立演示栈能从空库启动、检查和恢复。标准收件人 challenge 按浏览器和白名单合成账号隔离。Swagger 与演示快捷入口按明确开关启用，运维接口及 AI 凭据保留严格边界。

## 验收场景

- [x] 移除全局最新 OTP。两个独立浏览器会话、错误挑战、过期和重用、普通环境、匿名及员工运维访问均完成 HTTP 验证。
- [x] 随机生成并复用本机演示配置。Compose 等待五项服务健康，支持从专用配置传入可选模型代理，普通环境默认关闭演示入口和 Swagger。
- [x] 验证空库、重跑、造数中断与恢复、端口调整和用户继续操作。北京时间跨日通过真实 MySQL 的相邻自然日测试验证。浏览器实际打开合成签收凭证并核对 HTTP 响应。

## 验收记录

- **Source Branch / Source Commit**：`codex/interview-a-demo` / `1262ccf`，工作树基线 `8fcca98`。
- **Changed Files**：`compose.demo.yaml`、`.env.example`、README 演示段、`scripts/demo.ps1` 和种子脚本。Java 涉及演示账号、OTP 投递、运维访问控制和 AI 凭据；前端涉及角色选择、收件人登录和演示凭证链接。B 的 Python 文件及既有评测报告保持原样。
- **Tests / Test Results**：

  | 运行范围 | 命令、退出码与实测结果 |
  | --- | --- |
  | A1 基线复现 | `delivery/.\mvnw.cmd -B -ntp '-Dtest=ShowcaseAccessTests' test`（在 `delivery/` 中通过 wrapper 执行），退出码 1。两项回归分别在旧全局 OTP 和默认 OpenAPI 的 HTTP 200 处失败。日志 `%TEMP%/delivery-a-tdd-red.log`。 |
  | A1 先验 | `.\mvnw.cmd -B -ntp '-Dtest=ShowcaseAccessTests,RecipientAuthTests,RecipientAiSupportTests' test`，退出码 0，21 项。A1 Compose 五服务健康后，5517 上普通窗口和无痕窗口分别同时以张先生、李女士登录，收件人会话均返回 HTTP 200，ID 分别为 1 和 2。日志 `%TEMP%/delivery-a-a1-final.log`、`%TEMP%/delivery-a-compose-a1.log`。 |
  | 最终 Java 和打包 | `.\mvnw.cmd -B -ntp '-Dtest=ShowcaseAccessTests,ShowcaseDefaultsTests,RecipientAuthTests,RecipientAiSupportTests,IndustryAlignmentTests' package`，退出码 0，28 项真实 MySQL 测试通过且打包成功。越会话/错误挑战读码 404、无 CSRF 403、错误身份或验证码 401、过期/重用/超限被拒。普通环境不创建合成账号，匿名访问运维 401、操作员访问 metrics/prometheus 403，调度员可读指标。相邻自然日班次首尾相接，已有请假状态保留，午夜任务完成注册。日志 `%TEMP%/delivery-a-targeted-package.log`。 |
  | 治理兼容 | 合并执行时 `GovernanceTests.guardsRequestsAndCarriesTraceThroughCommittedOutbox` 在预期的第二次 500 前收到熔断 503。用基线和当前实现分别独立运行 `.\mvnw.cmd -B -ntp '-Dtest=GovernanceTests' test`，两次均退出 0，各通过 3 项。日志 `%TEMP%/delivery-a-verify-java.log`、`%TEMP%/delivery-a-governance-baseline.log`、`%TEMP%/delivery-a-governance-retry.log`。 |
  | 前端与自检 | 在 `web/` 运行 `npm ci`、`node --test 'tests/*.test.*'`、`npm run build`，均退出 0，49 项通过，类型检查及构建成功。根目录运行 `git diff --cached --check`、`node scripts/sync-doc-toc.mjs --check`、`docker compose --env-file .env.demo-2a785098e29d -f compose.demo.yaml -p delivery-interview-a config --quiet`，均退出 0。前端日志 `%TEMP%/delivery-a-web-{install,tests,build}.log`。 |
  | 空库与幂等 | `pwsh -File scripts/demo.ps1 -Action Up -EnvFile .env.demo-a1` 装载 8 票，退出 0。对 003 执行真实 `POST /staff/station-returns` 返回 200，MySQL 重跑前后均为 `STATION_RETURNED / NETWORK` 且只有一条 `STATION_RETURN_RECEIVED`。日志 `%TEMP%/delivery-a-a2-up.log`、`%TEMP%/delivery-a-advanced.log`。 |
  | 中断与恢复 | `-Action Reset -EnvFile .env.demo-a1 -WebPort 5527` 在真实 001 签收完成、首次失败登记前注入中断，抛错退出。5527 readiness 200，5517 停止监听。用旧配置检查被拒；部分场景中 001 仍为 `DELIVERED`，`Check` 和 `Up` 均抛错并保留已有结果。用该部分场景的配置执行 `-Action Reset -WebPort 5517`，新库完成 8 票。普通重跑保留配置文件哈希和初始里程碑，三份演示卷均在。恢复验证退出 0。日志 `%TEMP%/delivery-a-recovery.log`、`%TEMP%/delivery-a-recovery-verify.log`。 |
  | 实栈身份、凭证、客服 | OTP 申请、取码、登录依次 HTTP 202/200/200，发码响应的 `Cache-Control` 为 `no-store`。对应窗口的 Java 日志未出现所用手机号、challenge ID、验证码，构建产物未包含演示员工密码和 Java AI 凭据。向一次性 Java 容器传入旧 `local-ai-internal-token`，启动以非零退出并提示凭据无效。通过浏览器点击 001 的「查看签收凭证」，实际打开合成页面，HTTP 200。询问包裹当前状态时规则客服返回 HTTP 200、`degraded=false`。日志 `%TEMP%/delivery-a-runtime-security.log`、`%TEMP%/delivery-a-invalid-ai.log`。 [凭证样例截图](C:/Users/L/.t3/userdata/browser-artifacts/browser-screenshot-127-0-0-1-mxk1f6q1-640cfb16.png) |
  | 额度恢复后复查 | `pwsh -File scripts/demo.ps1 -Action Check -EnvFile .env.demo-2a785098e29d` 退出 0。五容器保持 healthy，8 票满足初始里程碑。当前数据库 `delivery_demo_2a785098e29d`，时区 `+08:00`，Flyway V28 成功。用一组临时进程变量复查配置隔离与恢复，合成库与端口依然正确。OpenAPI 返回 200，服务地址为 `http://127.0.0.1:5517`。 |

- **Unverified Items / Blockers**：无开发阻塞。待协调者安排独立 Review、批次全量验证、CI 和第二台机器复现。本轮北京时间自然日验证用例覆盖计划的两日边界及定时任务注册，实际容器等到午夜触发待验。外部模型、真实代理和真实短信未调用。

## Review 发现

- **审查者与基线**：开发自检覆盖 `8fcca98..1262ccf` 的差异、暂存范围及上述端到端证据。独立审查待协调者安排。

## 交接摘要

- 当前入口 `http://127.0.0.1:5517`。已有场景复查使用 `pwsh -File scripts/demo.ps1 -Action Check -EnvFile .env.demo-2a785098e29d`，首次部署按 README 使用默认配置文件。可从 `000726080001` 的收件人详情核对签收样例。负向现场复验可用另一场景的 `.env` 执行 `Check`，预期报出当前 MySQL 与所选配置不一致。配置校验入口为 `scripts/demo.ps1` 的 `Assert-DemoTarget`。
- 片区规则、入站、实收、派单和履约均经业务 HTTP 接口写入。合成上门约定和只指向合成页面的凭证链接由脚本补齐。造数中断时保留现场并切换新隔离卷；按原授权有效期处理跨日的待领件。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：无。演示浏览器的投递和读取使用单独的会话绑定入口，沿用标准登录的 CSRF、限流、过期、限次和原子消费。
- **需晋升的长期规则**：待协调者在批次集成时评估。

## 集成复验

- 独立审查 2fc06cdd，8fcca98..e7e43a0，PASS。已知低风险边界为手工替换上门合成约定后检查会保守判为部分装载，AI 关闭时调用方须先检查开关。
- codex/interview-integration 上增加 -ProjectName delivery-interview-<名称> 隔离多工作树。第一批共用核验见 B 票。负例可用第二个合成登录会话读取首会话的挑战，应拒绝。
