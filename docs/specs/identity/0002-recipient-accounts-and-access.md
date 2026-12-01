# 0002 收件人账号与登录

Status: dev-complete

## 问题陈述

收件人需要在自己的身份下查件和咨询。系统需要验证谁在使用收件人入口，并为后续的运单归属检查提供稳定的身份标识。

## 解决方案

在账号与身份模块中增加收件人账号。收件人在独立入口用手机号和验证码登录，登录后由服务端会话提供已验证的收件人标识。演示用预置的合成账号和模拟发送。查件与客服根据运单归属判断收件人能访问哪一票。

## 用户故事

1. 作为收件人，我希望用手机号和验证码登录，以便进入收件人服务。
2. 作为收件人，我希望主动退出，以便在共用设备上收回访问。
3. 作为收件人，我希望我的身份只用于收件人入口，以便员工端和收件人端的权限分别校验。

## 实现决定

- `identity` 管理收件人账号、验证码校验与会话。收件人账号有稳定标识和唯一的规范化登录手机号，无员工岗位或网点绑定，员工账号管理入口无权管理它。
- 使用 Spring Security 服务端会话。收件人入口解析收件人类型的会话，员工入口解析员工类型的会话。登录成功后建立收件人会话，退出或超时后要求重新登录。
- 验证码绑定对应账号和登录用途，有有效期、仅能成功使用一次。服务端限制发送频率与验证次数。演示使用模拟发送接口，公开登录接口和应用日志不返回验证码。
- 服务端向收件人服务提供已验证的收件人标识及其登录手机号。查件、添加包裹和客服由 `tracking` 校验目标运单的归属，使用服务端已验证手机号和可信运单资料。客户端提供的身份或手机号字段无授权效力。

## 测试决定

从公开登录入口和受保护的 HTTP 入口验收。使用两位合成收件人、一个合成员工和模拟验证码发送服务。收件人登录与会话测试可独立运行。

| 场景 | 可验收结果 |
| --- | --- |
| 收件人使用本人有效验证码登录 | 服务端建立收件人会话，受保护入口解析到对应的收件人标识。 |
| 验证码错误、到期、已用过、用于另一手机号或请求过于频繁 | 登录或发送请求被拒绝，无有效会话产生。 |
| 收件人退出或会话超时 | 旧会话无法访问受保护入口。 |
| 收件人访问员工入口、员工会话访问收件人入口 | 两个方向均拒绝访问，普通收件人无法获得员工岗位与权限。 |

## 范围之外

- 真实短信供应商、面向公众的注册、换绑手机号和账号找回。
- 运单归属确认、包裹进度展示和 AI 客服验收。对应流程见[收件人服务](../../MODULES.md#收件人服务)。

## 补充说明

联调时给两位合成收件人各准备一票运单，登记各自的合成手机号。让第一位收件人分别查询本人和第二位的运单，验证登录和逐票授权分别起作用。

## 交接证据 · CE-IDENTITY-01 · 2026-11-28

- **Source Branch** `codex/identity-0001`
- **Baseline** `2d1af7773bbae030b9ea4ed88d5ca4a4d556ba2e`（从 `7836a47` 快进，用户的 `AGENTS.md` 入口内容哈希未变，也未暂存）
- **Source Commit** `d57ded294465fc03ecd49ddc837eff4c51b5d10b`
- **Changed Files** `delivery/src/main/java/org/example/delivery/identity/` 下 `AuthSessions.java`、`EmployeeAuthController.java`、`EmployeeSecurity.java`、`RecipientAuthController.java`、`RecipientDemoInbox.java`、`RecipientLogin.java`、`RecipientPrincipal.java`；`delivery/src/main/resources/db/migration/V14__create_recipient_login.sql`；`delivery/src/test/java/org/example/delivery/RecipientAuthTests.java`；`web/recipient.html`、`web/src/App.vue`、`web/src/RecipientPage.vue`、`web/src/recipient.ts`、`web/vite.config.ts`。
- **业务契约** `POST /api/v1/recipient-auth/otp-challenges` 接收 `phone`，统一返回 `202`、`challengeId` 和北京时间 `expiresAt`。`POST /api/v1/recipient-auth/login` 接收 `phone`、`challengeId` 和 `code`。独立 `GET /api/v1/recipient-auth/session` 仅收件人可访问，共用 `/api/v1/auth/session` 按身份返回对应 DTO。员工入口仍要求员工权限。OTP 有效期 5 分钟，每号码至少间隔 1 分钟再发送，每挑战最多 5 次有效格式的验证尝试。成功消费和 `verified_at` 在一个 MySQL 事务内提交，发码受理响应和应用日志无明文验证码。
- **Tests / Test Results** 所有 Maven 命令从 `delivery/` 执行，使用 Java 21 和 `./mvnw.cmd -o '-Dmaven.repo.local=E:/delivery-dispatch/.archive/toolchain/maven-repository' -B -ntp`。
  - TDD 首轮用 `'-Dtest=RecipientAuthTests' test`。启动 Docker 后，基线 1 项因取码入口返回 `401` 而按预期失败。接通后同命令 1 项通过。第一次未启动 Docker 的尝试在 Testcontainers 初始化阶段报错，未计作红灯。
  - Code Review 的 Spec 与 Standards 分别检查票内范围、身份隔离、凭据及并发。两项问题用 `'-Dtest=RecipientAuthTests#demoSenderNeverDeliversToAnUnlistedAccount+failedDemoDeliveryDoesNotUseThePhoneCooldown' test` 复现，2 项预期失败。修正后只有两个预置号码有可验证挑战，模拟投递故障回收对应挑战，可立即重试。
  - 最终完整后端在原 Maven 参数后附 `'-Dspring.test.context.cache.maxSize=2' test`，MySQL 8.4.13 上共 82 项，失败、错误和跳过均为 0，其中收件人 8 项。验证验证码错用、过期、发送间隔、尝试上限、并发消费、退出、超时、双向身份隔离和北京时间 SQL 落库。包含既有员工、网点、履约和迁移回归。此前全量尝试因 MySQL `io_setup() failed with EAGAIN` 终止，缓存参数仅用于本次命令。
  - `web/` 执行 `npm.cmd run build`，Vue 类型检查和 Vite 构建通过；`node.exe --test tests/stationTime.test.ts tests/planningDraftPage.test.mjs` 共 4 项通过。
  - 独立浏览器验证先在 `delivery/` 执行上述 Maven 命令并附 `'-DskipTests' package` 打包，在独立 MySQL 8.4.13、Java `8089`、Vite `5189` 和 Edge CDP `9239` 上执行 `node.exe .archive/recipient-browser-check.mjs`。合成账号实际请求验证码，页面显示北京时间到期时间，输入模拟收件箱中的验证码登录。员工入口显示会话类型提示，员工片区请求返回 `403`，退出后会话返回 `401`。
  - `git diff --cached --check` 通过。检查了暂存差异和显式文件清单，代码提交不含工作树入口、环境文件和验收运行文件。
- **Unverified Items** 用户本人验收待进行。查件与逐票归属由后续 Ticket 验证。真实短信未接入。总管另行检查批次集成、PR 和 CI。
- **Blockers** 无。已恢复 Docker，并通过限制测试上下文缓存处理本机 AIO 容量问题。

### 实验读取范围

- 首轮读取 `E:/delivery-dispatch/AGENTS.md`，`README.md` 的当前任务入口，本模块原 Ticket 全文，`docs/ENGINEERING.md` 的时间约定、身份接口、用户认证和权限，`docs/DATABASE.md` 的 `recipient_account` 与验证码行。技能读取了 Matt `implement` 及其引用的 `test-driven-development`、`writing-good-tests.md` 和 `code-review`，并核对本机 `tdd` 标识对应内容。
- 后续定向补读 `docs/ROADMAP.md` 的员工与收件人登录行，`EmployeeSecurity`、`EmployeeAuthController`、`BeijingTime`、`AuthHttpClient`、相关迁移及已有升级测试，确认员工会话兼容、北京时间存储和 Flyway 版本。检查 `App.vue`、`PlanningDraftPage.vue` 中的共享会话调用、Vite 多入口和测试脚本，确认页面使用方行为。Code Review 两轴复读原票及变更区域，复读暂存差异用于验证修正和检查提交范围。

### 接续试点预审 · 2026-11-28

- 接续规则仅适用于本试点。每票结束在原 Ticket 复用既有交接字段，补齐状态、工作树与分支、基线与提交、关键约束及来源、已验证与未验证事项、阻塞和下一步。下次派工前用最近一次请求的 `input_tokens` 除以该轮 `model_context_window`，超过 25% 时评估换对话；缺字段则记为无法判断。
- 交接齐全且旧对话空闲时，新对话可接续同一职责。保留旧对话和工作树，避免同时写同一工作树。接续先用精简交接和具体任务核对票状态、基线、提交及适用约束，通过后再继续。独立预审沿用[交付审查规则](../../../.agents/skills/review-delivery/SKILL.md)和[交接范围](../../ENGINEERING.md#主协调者专用)。用接续后的首个请求和实际交付结果评价效果。

- 新 Identity 对话 `01a222d8-282e-7502-a47d-6fc4c11d71ff` 用本票、工程规范和 `2d1af77..d57ded2` 恢复基线、实现边界及测试证据，并完成只读独立预审。保留原对话和工作树。票状态仍为 `dev-complete`，待批次集成。
- P3 待核对发码契约。模拟投递写入故障时，实际投递路径可能返回 `503`，未进入投递的号码可返回 `202`。原票约定统一受理响应。批次验收前对齐故障时的公开响应，并核对两类号码行为。
- 待集成核验员工会话和双向身份隔离。本地 `EmployeeAccounts.java` 有相关角色校验改动，`App.vue` 两边都改了但当前变更行未重叠。本轮核对了实际差异和测试源码，复用原票结果，未重跑测试。

### T3 定向回归 · 2026-11-30

- 在原 Identity 工作树和 `codex/identity-0001` 上，从 `d57ded2` 追加测试提交 `f7fcf3a`。新增回归验证持有效 CSRF 的员工调用收件人发码和登录均返回 `403 FORBIDDEN`，未创建或消耗挑战、未增加验证次数，原员工会话仍可用。
- 使用 Java 21、真实 MySQL 8.4.13 和北京时间。在本票 Maven 参数上追加 `'-Duser.timezone=Asia/Shanghai' '-Dtest=RecipientAuthTests#employeeWithValidCsrfCannotIssueOrUseRecipientOtp' test`，1 项通过。再使用 `'-Dtest=RecipientAuthTests'` 跑该套件，9 项通过，失败、错误和跳过均为 0。总管核对本地提交和 Surefire 报告。
- 该提交只改测试。票仍为 `dev-complete`，待批次集成，发码故障时的公开响应契约仍待核对。

### 本地复验

用独立演示库和空闲端口，以 `local,recipient-demo` 启动 Java。打开 Vite 的 `/recipient.html`，用 `10000000101` 或 `10000000102` 获取验证码。模拟收件箱默认是工作树 `.archive/recipient-inbox`，可用 `delivery.recipient.demo-inbox` 覆盖。文件以 `recipient_account.id` 命名。输入验证码后确认显示已登录，查员工 `/api/v1/staff/areas` 返回 `403`，再退出并确认 `/api/v1/recipient-auth/session` 返回 `401`。
