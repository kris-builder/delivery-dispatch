# F Linux CI、浏览器回归与面试交付

**所属 Spec** [courier/0001-trip-delivery-workbench.md](../../../docs/specs/courier/0001-trip-delivery-workbench.md)

**状态** `batch-verified`

**前置依赖 / Worktree** F 先以 `e683922`（A–D 接口已集成）在独立工作树实现 CI 与演示文档。E 浏览器回归、D 导航与 C 追溯由协调者合批。初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 F 节为完整验收条件。

## 业务结果

Linux Compose 能无个人密钥验证登录、造数、真实查件和确定性客服；README 首屏可按真实流程演示。G 保留为交接单中的专项实验计划。（注：AI 客服与 Python 服务已随 ADR-049 整体移除，Compose 现为 mysql/redis/backend/web 四服务，冒烟改验 businessContact；以下客服/Python 历史证据仅作归档参考。）

## 验收场景

- [x] 保留后端 verify、JaCoCo、前端检查、Python 测试与确定性评测、目录校验。独立 Compose 冒烟等待五服务，经 nginx 验证，保留脱敏诊断并清理隔离项目。实现及本机复跑通过，GitHub 执行见待验证项。
- [ ] README 记录真实启动、实际截图、复验和现有限制。逐批留证，区分开发自检、独立审查、合批验证、CI、用户亲测与外部依赖。

## 验收记录

- **Source Branch / Source Commit**：`codex/interview-f-ci` / `0293538d3d3bc72745ff6ae7446105c197c9a490`。
- **Changed Files**：`.github/workflows/ci.yml`、`scripts/demo.ps1`、`scripts/test-demo-smoke.ps1`、`compose.demo.yaml`、三处 `.dockerignore`、`ai-agent-service/eval/run_eval.py`、`README.md` 及本票。集中返修只修改 `scripts/test-demo-smoke.ps1`、`scripts/seed-showcase-demo.ps1`、`scripts/seed-planning-draft-demo.ps1`、`scripts/seed-settlement-demo.ps1` 与本票。
- **Tests / Test Results（开发自检）**：
  - Windows PowerShell 7.6.9，Docker Desktop Linux Engine 29.8.2、Compose 5.5.1。运行 `pwsh -NoProfile -File scripts/demo.ps1 -Action Smoke -ProjectName delivery-interview-f -WebPort 5533`，退出 0。五服务健康，Flyway 建表后运单表 0 行，经 nginx 员工登录并装载 8 票，逐票查询 MySQL 确认初始里程碑。收件人挑战 202，OTP 读回、登录、清单、详情与客服均 200；`000726080001` 实际当面交付，查件与客服交接时间一致，`degraded=false`。脚本汇报容器、网络、卷与三张镜像标签已清理。本机日志为 `%TEMP%/delivery-interview-f-windows-smoke.log`。
  - WSL Ubuntu 26.04.1 在大小写敏感的 Linux 文件系统展开 Git 的 LF 文件，经 Linux Docker CLI 与本机 Docker Desktop Engine 启动真栈，PowerShell 7.4.13 使用 .NET invariant 模式。首轮业务断言通过，PowerShell 对隐藏文件的删除返回 1。改用按路径删除后，在 `bash -o pipefail` 下以 CI 同款 `pwsh -NoProfile -File scripts/demo.ps1 -Action Smoke -WebPort 5533` 复跑，退出 0。两轮 Linux 都经宿主回环的 nginx 完成 8 票、OTP、查件和规则客服。复跑使用随机项目，注入的合成 Compose 与模型变量未覆盖临时配置，客服仍为 `deterministic`。确认容器、网络、卷、项目镜像标签和临时配置均已清理，初次遗留配置也已移除。本机日志为 `%TEMP%/delivery-interview-f-linux-ci-smoke.log`。GitHub 使用 Ubuntu 24.04 托管 runner 的 Docker 与 PowerShell，依赖缓存和冷启动时间需在托管 runner 取证。
  - 端口冲突负例用独立 Redis 对照容器先占用 5534，再运行 `-Action Smoke -ProjectName delivery-interview-f-port-test -WebPort 5534`。脚本退出 1，日志报告端口冲突、五服务状态和固定分类，清理本次项目及配置。对照容器仍运行，随后由测试单独停止。本机日志为 `%TEMP%/delivery-interview-f-port-failure.log`。
  - 按 README 在本机复跑 `-Action Up`、`-Action Check` 与 `scripts/seed-settlement-demo.ps1 -ApiPort 5533 -DemoPassword <当前合成配置密码>`，使用 `delivery-interview-f` 与独立配置，均成功。经 nginx 查得 `000726080001` 计提 2.40 CNY，`000726080007` 扣减 −3.00 CNY、冲正 +3.00 CNY，冲正的 `refLedgerId` 等于扣减 ID。复验项目随后清理。本机日志为 `%TEMP%/delivery-interview-f-readme-smoke.log`。
  - 在 `ai-agent-service/` 以 `LLM_ENABLED=0` 执行 `python -m pytest` 与 `python eval/run_eval.py --mode offline --output-dir <新临时目录>`，均退出 0。61 项 Python 测试通过，确定性评测 120/120，模型调用 0。生成的 Markdown 仅末尾一个换行，段间未见连续两个空行。
  - `actionlint -color=false .github/workflows/ci.yml`（1.7.9）、`node scripts/sync-doc-toc.mjs --check`、`git diff --check` 均退出 0。CI 后端 verify 与 Compose 构建统一使用仓库 Maven Wrapper（3.10.1）；GitHub 后端 Job 会输出实际版本。
- **Unverified Items / Blockers**：GitHub Ubuntu 24.04 四个 Job、JaCoCo CI 产物、独立复审、C/D/E 集成浏览器回归、E 实际截图、最终批次结果及用户亲测待协调者验证。真实扫码枪、承运商、高德、RocketMQ、XXL-JOB 和真实外部模型仍需对应环境。

## Review 发现

- **审查者与基线**：协调者转达独立审查发现，集中返修基线为 `a0a7dba`。
- **有效发现**：员工造数、草案造数和派费造数的回环 HTTP 调用需要显式绕过代理；镜像前缀匹配会把名称相近的其他项目标签误判为冲突；员工造数请求失败时，冒烟报告缺少路径和状态。
- **返修与定向证据（开发自检）**：
  - 三个造数脚本的登录、CSRF 和业务请求均显式使用 `-NoProxy`。草案、派费脚本用本机 HTTP 夹具，在 `HTTP_PROXY` 已设置、`NO_PROXY` 未设置的进程内完成各自流程，代理接收 0 次。相关脚本的 PowerShell 语法解析通过。
  - Windows Docker Desktop 上设置 `HTTP_PROXY` 指向实际监听的本机 HTTP 代理，移除 `NO_PROXY`。未加 `-NoProxy` 的回环对照请求实际进入代理并收到 502。运行 `pwsh -NoProfile -File scripts/demo.ps1 -Action Smoke -ProjectName delivery-interview-f -WebPort 5533`，复跑退出 0。代理只收到对照请求；五服务健康、空库 0 行、员工登录与 8 票造数、收件人 OTP、查件与规则客服均通过。首轮 Docker Hub 授权连接超时，复跑沿用工作站的 HTTPS 代理处理镜像获取。冒烟日志为 `%TEMP%/delivery-f-review-proxy-smoke.log`。
  - 镜像冲突检测、删除与复核都使用 `<项目>-backend:latest`、`<项目>-ai:latest`、`<项目>-web:latest`。预置准确 Web 标签时，脚本退出 1 并保留该标签；移除对照标签后，真栈正常完成并清除三张镜像标签、容器、网络、卷和临时配置。名称仅前缀相同的对照镜像标签保留到测试单独移除。
  - 对真实本机 HTTP 夹具强制触发 CSRF 403、员工登录 401 和实收 409。复用冒烟的错误流静默调用，三个失败分别输出 `Get /auth/csrf`、`Post /employee-auth/login`、`Post /staff/inbound-batches/{id}/receipts` 及实际 HTTP 状态。夹具的密码、响应体、请求 ID 响应头和动态资源 ID 均未进入日志。
- **复审结论**：待独立复核。既有 Windows、Linux、Python 和前端证据沿用，本轮只补脚本受影响的验证。

## 交接摘要

- 先用当前实现复现，再补针对性回归。以实际运行证据区分内存、真实服务和外部依赖；使用隔离端口与库，不推送、不合并、不调用付费模型。
- 用户复验可用 README 首屏的 `000726080003`。配送员尝试关趟，核对未结件拦截；再用网点操作员实际收回，检查调度待办减一与收件人返站记录。页面入口见 `web/src/CourierWorkbenchPanel.vue` 和 `web/src/StationReturnPanel.vue`。E 截图与合批结果由协调者补齐。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 改造前基线证据（北京时间 2026-12-12）

- **基线** GitHub `main` 与本地均为 `93d81494f6a4548fb0c5026e27040c306a4a5455`。基线工作树干净。
- **前端本地检查** 在 `web/` 执行 `node --test tests/*.test.*` 与 `npm run build`，均退出 0。49 项通过，0 失败或跳过。该组包括源码/行为测试及构建。
- **真实服务和库** 在独立 Compose 项目 `delivery-interview-baseline`、Web 5520、独立 MySQL 库执行 `up -d --build --wait --wait-timeout 120` 后运行当前 `seed-showcase-demo.ps1`，完成 8 票，退出 0。脚本的合成上门约定直接写库，其余履约走真实 HTTP。
- **MySQL 实际值** `SELECT stage, holder_kind, COUNT(*) FROM parcel GROUP BY stage, holder_kind` 返回 `DELIVERED/RECIPIENT = 1`、`IN_STATION/NETWORK = 4`、`OUT_FOR_DELIVERY/WORKER = 1`、`PENDING_STATION_RETURN/WORKER = 2`。凭证路径通过 nginx 请求实际返回 `404 text/html`。
- **浏览器实证** 本机 Edge 独立会话，1440×900 调度登录后为最新批次 8 票发 8 次单票查询，模拟结算呈现与实际待返站状态冲突的虚假签收罚款。390×844 收件人走标准 OTP，打开 `000726080001`，SSE 返回 HTTP 200、按北京时间显示实际当面交接、`holderKind=RECIPIENT`、`actualDelivery.kind=DELIVERED_TO_RECIPIENT`、`degraded=false`。首次快捷登录成功但脚本正则过窄，已改为断言返回的具体事实；一次快速重复启动在登录阶段超时。
- **离线模拟** 在 AI 镜像内 `--network none` 调用 `run_mode(cases, None)`，现有夹具 120/120，仅移除 pickup 工具不提供的 `actualDelivery` 后 108/120，失败为 actual-home 与 actual-locker 各 6 题。未改评测文件或报告。
- **外部依赖** 镜像构建实际拉取依赖。客服使用规则模式，未调用外部模型。基线证据不能替代变更后真库、联调、浏览器及独立审查。

- **返站与关趟基线** 独立演示库 HTTP 实测：关趟先返回 409 且冲突含 `000726080003`。操作员收回后，MySQL `stage / holder_kind / DELIVERY_FAILED 数 / STATION_RETURN_RECEIVED 数` 从 `PENDING_STATION_RETURN / WORKER / 1 / 0` 变为 `STATION_RETURNED / NETWORK / 1 / 1`。调度待返站 total 从 2 变 1。同键同请求返回完全相同的 200 响应，同键改运单与新键重复均 409。其余未结件另行实际收回或装车回库后，关趟 200 CLOSED。基线仅 HTTP 验证返站变更，浏览器及跨网点负例仍需 E 的验收版本验证。
- **结算写入口基线** 实际通过 API 计提 `000726080001` 2.40，用独立合成运单 `000726080007` 执行 -3.00 扣减及 +3.00 冲正。审批以同键重放返回同一流水；MySQL 只含三条相应记录，扣减金额仍为 -3.00，冲正指向扣减流水。基线结算页面仍使用内置模拟数据。

## 第三批集成验收

- 最新 GitHub main 与开发起点一致，均为 `93d81494f6a4548fb0c5026e27040c306a4a5455`。验收分支 `codex/interview-integration`。实际文件以 `git diff --name-status main..codex/interview-integration` 和各原票 Changed Files 为准。
- 真实运行使用 MySQL 8.4.13、Redis、Java、Python 规则服务和 nginx。Edge 从独立新库执行返站回归，原地刷新保留已打开的详情和结算。待返站 2 → 1 → 0，跨网点 404，未结件关趟 409，同键重试未重复写入，最后关趟 200。详见 [E 原票](../courier/05-interview-station-return-e2e.md)。
- 本机隔离演示已重置为可操作的起始状态，端口 5534，配置 `.env.demo-3930b63b295d`。`pwsh -NoProfile -File scripts/demo.ps1 -Action Check -ProjectName delivery-interview-final -EnvFile .env.demo-3930b63b295d` 退出 0。真库共有 8 票，003 的结构化收件人是张先生且仍待返站。真实写入口生成 001 派费 +2.40，007 扣减 -3.00 与冲正 +3.00，冲正引用原流水 2。无关联的 003 展示空流水。
- 真实 Java HTTP/MySQL 定向回归 32 项通过，第一批跨服务集成另有 15 项。结算补充对账断言后定向 1 项通过。最后前端 53 项通过，类型检查、生产构建、目录行号检查及 Git 空白检查通过。
- Python 测试 61 项通过，确定性评测 120/120。真实跨进程联调使用规则模式。模型超时、非法排序、工具拒绝与浏览器丢回包由注入复现，外部模型质量、人工盲评、真实短信和实体扫码枪待验证。
- Linux PowerShell + Linux 文件系统 + Docker 真栈冒烟已在 F 工作树执行。GitHub 托管 CI、JaCoCo 产物及主干全量验收等待 PR 流程。执行人自测、独立审查和本地批次验证详见各票。
- 建议 PR 标题为 feat(demo) 打通逐票追溯、返站演示和真栈验证。任选一票可核对保管责任、异常处理和关联流水。

## G 专项实验计划

- Java 性能可用固定合成数据、相同 JMeter 参数，关联慢请求和数据库操作。预热后测端点 P95、P99、错误率及落库数，再对单一瓶颈前后对照。
- Java 可靠性可在隔离环境暂停 Redis 或 AI 服务，观测主流程、降级、积压和恢复后是否重写。真实 RocketMQ、XXL-JOB 单独联调。
- AI 应用可用未见口语题和规则基线进行人工盲评，逐题对照事实依据、下一步、延迟和成本。
- 可观测性可对照同一时间窗的请求延迟、队列、降级率和待返站量，避免在指标标签里放运单号或手机号。
- F 独立复审 27fb5590 通过。最终集成版设置不可达的宿主 HTTP_PROXY 后再执行 `pwsh -NoProfile -File scripts/demo.ps1 -Action Smoke -WebPort 5535`，真实 nginx 登录、8 票装载、OTP、查件、客服均通过，退出 0，仅清理本次冒烟项目。
