# 05 配送员工作台上游拦截 SSE

**所属规则** [履约拦截 Spec](../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md)与[Stage 5 路线图](../../../docs/ROADMAP.md#mvp-过关后怎么补)

**状态** `merged`（PR #29 · Merge Commit `97f3b98a287b2dba5d8b11399502e15f53c0d4d7`）

**基线与依赖** 开发从 PR #28 通过 CI 的提交接续，推送前核对实际合并基线。复用已合入的拦截回调、异常待办、会话授权和配送员工作台。

## 业务结果

- 配送员打开工作台时可收到本人当前实际保管包裹的上游拦截待办提醒。服务端按当前有效会话、同网点与实际保管人确定可见范围，客户端不传身份或网点订阅。其他配送员、其他网点或无有效会话时不可获得对应包裹数据。
- 先提交已有 Webhook 事务，再通知已连接的工作台刷新该配送员可见的有效拦截待办。回滚及同一幂等请求重放均不生成新通知。初次连接与断线重连以 MySQL 中仍有效的待办恢复提示。
- 复用配送员工作台提醒体验。退款拦截与改址分别显示对应原因和网点跟进指引，提示和确认本身不写交接、退回或派送结果。已有服务器端履约校验继续生效。
- 当前演示以单应用实例为部署范围。传输中断时仍可通过当前待办读取恢复。RocketMQ 消息投递由 Stage 6 承接。

## 验收场景

- [x] 真实 HTTP 与 MySQL 验合法已保管运单的回调提交后通知实时到达，并核对待办落库。外网点和同网点其他配送员不能看到该件提醒。
- [x] 重放相同 Webhook 不新增通知，失败回调不通知。断线后仍开放的待办在重连时恢复，已解决或已转移保管的件不再提示。
- [x] 会话失效或者角色变化后不继续交付业务事件。接收、断开和重连不影响普通查件和核心写接口。
- [x] 配送员工作台用合成数据真实浏览器验通知、断线恢复和两类原因展示。记录后端定向测试、前端测试与构建，独立审查复用证据。

## 验收记录

- **Source Branch / Source Commit**　`codex/fulfillment-s5-intercept-sse` / `e28ee1f353e99c30b176a0f43d55d08137599d6c`。实际从 PR #28 源分支提交 `951a917e9f9d33481c8609fe573f1808cb2b1f13` 接续，本地与 `origin/codex/presence-0001-02` 的跟踪引用对齐。
- **Changed Files**　履约模块新增 `CourierInterceptController`、`CourierInterceptNotifications`，由 `ExternalIntercepts` 注册提交后通知。`EmployeeAccounts` 复用账号有效性校验，`EmployeeSecurity` 允许已授权 SSE 请求完成异步响应。`CourierWorkbenchPanel.vue` 接入提醒。回归位于 `CourierPickupHttpTests.java` 与 `courierWorkbench.test.mjs`。
- **接口**　`GET /api/v1/staff/me/intercept-events` 使用员工会话及配送员岗位，仅发送 `refresh` 事件。`GET /api/v1/staff/me/intercept-tasks` 返回本人当前实持的开放拦截待办，元素含 `exceptionId`、`waybillNo` 和 `kind`。页面在初次连接、重连及收到信号时读取，确认状态仅保存在当前工作台。
- **Tests / Test Results**
  - `delivery` 执行 `./mvnw.cmd -Dtest=CourierPickupHttpTests test`，退出码 `0`，真实 HTTP 和独立 MySQL 8.4.13 共 14 项通过。核对实际领件后落库并触达本人，同站其他配送员和跨站均收不到，未登录及非配送员无法读取。错误签名、回执写入失败导致回滚及幂等重放均无刷新事件。重连读到开放任务，解决或实物回库后排除。角色变化及注销后已打开的流停止发送事件，普通运单查询、当前趟次和回库接口通过。日志 `%TEMP%/s5-intercept-http-delivery.log`。
  - `web` 执行 `node --disable-warning=ExperimentalWarning --test tests/*.test.mjs tests/*.test.ts` 与 `npm.cmd run build`，均退出 `0`。26 项通过，构建包含 `vue-tsc --noEmit`。覆盖晚到的响应无法恢复已被新请求替代的旧提醒、连续提醒、确认无写入和卸载关闭。日志 `%TEMP%/s5-intercept-front-final.log`、`%TEMP%/s5-intercept-build-final.log`。
  - 2026-12-05 北京时间，独立 MySQL `33457`、Java `18457`、Vite `15457`，使用 T3 浏览器登录合成配送员。带签名退款回调 `200` 后，已连接的浏览器收到 `refresh` 并显示退款与返站指引。流使用 45 秒连接窗口，结束期间提交改址回调 `200`，浏览器自然重连并显示改址与核实地址指引。复测确认后弹层关闭，两类待办仍为 `OPEN`，包裹仍为 `WORKER / OUT_FOR_DELIVERY`。浏览器夹具直接设置合成保管事实，实际领件和返库由上述真实 HTTP 测试覆盖。日志 `%TEMP%/s5-intercept-browser.log`、`%TEMP%/s5-intercept-browser-mysql.log`。
- **开发自检**　核对当前会话、角色和实持范围，事务提交前仅登记本地事件，通知发送与浏览器读取均在事务提交之后。单实例使用有界发送队列，瞬时丢信号由重连或工作台刷新重新读取 MySQL。执行 `git diff --check` 通过。
- **Unverified Items / Blockers**　无开发阻塞。待核对 PR #28 合并基线及批次集成验证。按票面范围未跑全量 `verify`，实网代理和多实例投递未验。

## Review 发现

- **审查者与基线**：T3 Sol low 只读审查 `951a917..38aaf75`。
- **有效发现**：无代码返修项。合并清单要求补 SSE 和待办接口契约，已补履约 Spec 与接口目录。
- **审查结论**：PASS WITH MERGE CHECKLIST。复用 14 项后端、26 项前端、构建及浏览器证据。实网代理与多实例尚未验证。

## 集成验收

- 协调者提 PR 前在受审提交运行完整 Maven verify，167 项通过、0 失败、0 跳过。PR #29 必需前后端 CI 通过并合入 main。实网代理与多实例仍待验证。
