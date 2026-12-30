# E 投递失败至实物收回演示

**所属 Spec** [courier/0001-trip-delivery-workbench.md](../../../docs/specs/courier/0001-trip-delivery-workbench.md)

**状态** `batch-verified`

**前置依赖 / Worktree** A、C、D，收件人查件与问答依赖 B。产品基线 `93d8149`，本票开工基线 `e683922`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 E 节为完整验收条件。

## 业务结果

沿用 A 的 8 票合成场景，领件和初始失败由种子脚本调用真实接口。配送员单票签收 002，操作员先收回 004，再以 003 串起失败待返站、实物收回和关趟。配送员、调度员、操作员和收件人分别使用独立浏览器会话。

## 验收场景

- [x] 003 失败后仍由配送员保管，有效尝试 1 次。签收 002、收回 004 后调度待返站从 2 降到 1，列表只剩 003。未清关趟 HTTP 409 `TRIP_UNSETTLED_PARCELS` 并列出 003，跨网点操作员扫描 HTTP 404 `RESOURCE_NOT_FOUND`，MySQL 关键行无变更。
- [x] 本网点收回后先核对 MySQL 已提交，再在浏览器模拟连接重置。操作员看见「结果待确认」，重试复用键和请求体，HTTP 200 返回同一结果。同键换运单 HTTP 409 `IDEMPOTENCY_KEY_REUSED`，新键重复 HTTP 409 `PARCEL_STATE_CONFLICT`。003 仅增加 1 笔 `STATION_RETURN_RECEIVED` 及对应的 `WORKER → NETWORK` 交接，投递尝试仍为 1 次。
- [x] 收回后调度刷新待返站从 1 降到 0，查件显示本网点保管。配送员刷新后 003 进入已处理，收件人刷新后看到「网点已收回」，时间线保留失败和实收两个节点，接口时间带 `+08:00`。关趟 HTTP 200，MySQL 趟次为 `CLOSED`。
- [x] 张先生对本人 003 两次点击「现在谁在保管」，Java 经 Python 确定性规则服务生成答复，通过真实 SSE 渲染。收回前为配送作业人员，收回后为网点，两个答复均 `degraded=false`。
- [x] Edge 浏览器回归覆盖 390×844 手机视口、1366×768 和 1440×900 桌面视口。主线动作可操作，截图里调试折叠默认收起，仿真状态栏已移除。

## 验收记录

- **Source Branch / Source Commit** `codex/interview-e-return` / `16ab287ba334805bdcd23db9ff14bc0a4f9b5dea`。验收记录另作本地提交。
- **Changed Files** `web/src/CourierWorkbenchPanel.vue` 用稳定分组标识恢复单票投递入口和筛单；`web/src/RecipientPage.vue`、`web/src/demoData.ts` 展示实收状态；`web/src/PhoneShell.vue`、`web/src/theme.css` 移除装饰状态栏；新增 `web/tests/station-return.e2e.mjs`。
- **Tests / Test Results** `node --test web/tests/*.test.*` 52 项通过，`npm run build` 通过（含 `vue-tsc --noEmit`），`git diff --check` 通过。`delivery-interview-e` 五个容器健康，nginx 经 Java、MySQL 8.4.13、Redis、Python 离线规则服务运行。2026-12-13 在两个独立新卷 `96817441aec1`、`c63f299be45c` 上执行 `node web/tests/station-return.e2e.mjs`，两轮退出码均为 0，浏览器页面异常 0。第二轮额外验证扫码键盘 Enter 后缀，Edge `158.0.4370.61`。
- **Unverified Items / Blockers** 当前无功能阻塞。现场扫码枪、真实手机与真实公网弱网、外部模型和全量后端/CI 本票未验。失包注入覆盖当前页面收到网络错误后重试。003 的首次领件和失败登记发生在种子脚本中，浏览器回归读取这段真实历史并复验失败登记同键回执。独立审查待批次协调。

## Review 发现

- **开发自检** 基线实跑发现「派送中」分组仍用旧文案「待送」匹配，造成在途件误显示「已结清」并缺少签收和失败登记入口。收件人对 `STATION_RETURN_RECEIVED` 原来落入默认「运输中」。通过实际浏览器入口修复并回归。
- **独立审查** 待批次协调。

## 交接摘要

### 复跑与恢复

在 E 工作树根目录执行。初次启动创建 `.env.demo`，其中包含演示员工口令。容器已跑过主线时，将 `-EnvFile` 指向当前生效的场景配置执行 `Reset`。脚本输出本次新文件，旧卷保留；将 `E_RETURN_ENV` 指向新文件。每轮使用独立输出目录。

```powershell
pwsh -File scripts/demo.ps1 -ProjectName delivery-interview-e -WebPort 5532
# 已操作过的场景用下面的命令切换到新卷，替换为当前生效的文件名
pwsh -File scripts/demo.ps1 -Action Reset -ProjectName delivery-interview-e -WebPort 5532 -EnvFile .env.demo

$toolDir = Join-Path $env:TEMP 'delivery-e-playwright'
npm install --prefix $toolDir playwright@1.65.2
$env:E_RETURN_PLAYWRIGHT = Join-Path $toolDir 'node_modules/playwright/index.mjs'
$env:E_RETURN_CHANNEL = 'msedge'
$env:E_RETURN_ENV = '.env.demo' # Reset 后改成其输出的新文件名
$env:E_RETURN_OUTPUT = "logs/interview-e/$(Get-Date -Format yyyyMMdd-HHmmss)"
node web/tests/station-return.e2e.mjs
```

手工投屏可在不同浏览器配置文件分别打开 `http://127.0.0.1:5532` 和 `/recipient.html`。小陈签收 002，许楠在「补分·返站」收回 004，调度周刷新后点「待返站」，张先生在 003 详情问保管方。小陈尝试关趟时页面指出 003。许楠扫描 `000726080003` 并确认实收，调度、小陈和张先生刷新后各自查看实收结果，再由小陈关趟。跨网点账号、回包丢失及键冲突使用回归脚本复验。

本地 5532 当前保留第二轮跑完后的已关趟场景，对应 `.env.demo-c63f299be45c`。从此状态演示全过程时，以它为 `-EnvFile` 执行 `Reset`。

### F 取证

- 两轮各保留 10 张真实截图。`http` 区记录状态码、问题码及截断哈希后的请求标识、链路标识、幂等键。`mysql` 区按阶段留存持有人、趟次、版本、尝试数、实收事件、交接和回执对照。[首轮结果](E:/delivery-dispatch/logs/interview-e/run-96817441aec1/results.json) · [复跑结果](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/results.json)
- F 优先使用第二轮截图。[配送失败待返站](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/01-courier-pending-390.png) · [调度待办](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/02-dispatch-pending-1440.png) · [弱网提示](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/05-return-uncertain-390.png) · [操作员实收](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/06-operator-returned-390.png) · [收件人收回后问答](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/09-support-network-390.png)
- [前端自检日志](E:/delivery-dispatch/logs/interview-e/web-tests.log) · [构建日志](E:/delivery-dispatch/logs/interview-e/pilot/web-build.log) · [复跑重置与种子日志](E:/delivery-dispatch/logs/interview-e/reset-repeat.log) · [浏览器复跑日志](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/browser.log) · [Python 确定性模式及两次实际调用](E:/delivery-dispatch/logs/interview-e/run-c63f299be45c/ai-service.log)

## 偏差登记与知识晋升

- **偏离原 Spec 的改动** 无。
- **需晋升的长期规则** 无。

## 第三批集成浏览器复验

- E 独立审查 20c950b9，e683922..32ab78f，PASS。扫码用键盘 Enter 后缀模拟，未接真实扫码枪。
- 合入追溯与真结算后，`node web/tests/station-return.e2e.mjs` 在隔离栈 5534 和新 MySQL 卷退出 0。保留概览详情、让操作员收回 003、原地刷新，待返站数 2 → 1 → 0。详情包含实际交接和「第 1 次 · 联系不上收件人」，关联流水为空。收录 Playwright + Edge 三种视口、4 个业务角色与异网点负例，`pageErrors=[]`。证据在本机 `E:/delivery-dispatch/logs/interview-final/results.json`，可用本票复跑命令重建。
- 已将 5534 重置为新空库演示场景，并生成 8 票与结算样例。SQL 复核 003 为张先生、待返站。直接按 README 首屏演示即可。场景配置为集成工作树内 `.env.demo-3930b63b295d`。凭据仅在本机配置文件。
