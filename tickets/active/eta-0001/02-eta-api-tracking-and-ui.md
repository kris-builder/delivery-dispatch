# 02 ETA 查询接口、收件人追踪集成与前端展示

**所属 Spec** [eta/0001](../../../docs/specs/eta/0001-in-transit-delivery-estimate.md)、[tracking/0001](../../../docs/specs/tracking/0001-recipient-parcel-tracking.md)

**状态** `merged`

**前置依赖 / Worktree** 基线 `d745f024656d9459fbe67d4053ec601af1347ba1` 已包含 V18 与 V19，开发分支为 `codex/eta-02-api-ui`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/eta/0001-in-transit-delivery-estimate.md`、`docs/specs/tracking/0001-recipient-parcel-tracking.md`
- **工程规范**：`docs/ENGINEERING.md`（按现行顶部目录定位核心接口、认证授权、错误响应与开发验证）

## 业务结果

1. 网点员工可查询在途运单的预计送达时段、更新时间、`remainingStops` 及可核对依据；已交付或不在有效趟次时展示真实履约状态与实际交接时间。
2. 收件人查件详情复用同一有效 ETA 时段；跨账号或未授权访问严格保持同构 `404 RESOURCE_NOT_FOUND`（`X-Request-Id` 仅放响应头），且**绝不触发该票 ETA 重算或路线查询**。
3. 前端新增 `web/src/EtaPanel.vue` 并在配送员/网点/收件人界面接入（支持路线停靠序调整与实时估时刷新、无估时降级展示）。

## 验收场景

- [ ] 网点员工与本人收件人读到同一最新 `route_version` 的 ETA 时段、更新时间与剩余站数；配送员改序后页面反映新版本估时。真实 HTTP 已验证两端读到版本 2，浏览器交互待批次验收。
- [x] 他人收件人或外网点员工请求返回同构 404/403 拒绝，且 `eta_estimate` 表无新增或重算副作用。
- [x] 已交付运单只展示实际交付时间与去向，不显示过时估时窗口。

## 验收记录

- **Source Branch / Source Commit** `codex/eta-02-api-ui` / `1981b48f831c949f5899bec733268955921eeb53`
- **Changed Files** `delivery/.../eta/{RouteEstimateController,RouteEstimates,TripRoutes,TripEta}.java`、`fulfillment/WaybillLookup.java`、`tracking/RecipientParcels.java`、`TripEtaMySqlTests.java`、`docs/ENGINEERING.md`、`web/src/{EtaPanel,TripStopOrderPanel,CourierWorkbenchPanel,WaybillLookupPanel,RecipientPage}.vue`、`web/src/{etaApi,recipientApi}.ts` 及前端回归夹具和北京时间断言。复用 V18 的 `trip_stop`、`trip_stop_item`、`eta_estimate`，迁移文件差异为零。
- **Tests / Test Results**
  - 基线重放使用相同新增 HTTP 用例，`mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 -Dtest=TripEtaMySqlTests#httpSharesCurrentEstimateAndRejectsForeignReadsWithoutWrites test` 退出 1，1 项按预期失败，基线估时请求为 403，断言期望 200。日志 `logs/eta-02-baseline-red.log`。
  - 从 `delivery/` dot-source `. ..\scripts\use-local-tools.ps1` 后执行 `mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 verify`，退出 0，135 项通过。环境为 MySQL `8.4.13`、`--default-time-zone=+08:00`、`--innodb-use-native-aio=OFF`，Java 使用本机 JBR 25 以 `--release 21` 编译。日志 `logs/eta-02-verify.log`。
  - 最终定向执行相同参数的 `mvnw.cmd -Duser.timezone=Asia/Shanghai -Dspring.test.context.cache.maxSize=1 -Dtest=TripEtaMySqlTests test`，退出 0，5 项通过。覆盖真实登录、首次确认、改序和跳站、站序读取权限、本人和网点读同版、拒绝前后 `eta_estimate` 内容逐行一致、交付实际时间与去向、回库与关趟直接检查 `superseded_at`。日志 `logs/eta-02-mysql.log`。
  - 从 `web/` 运行 `node --test tests/*.test.*` 和 `npm run build`，退出均为 0，22 项通过且类型检查与打包通过。Vue 组件渲染检查覆盖跨午夜、暂无估时和已交付三个分支。日志 `logs/eta-02-web-tests.log`、`logs/eta-02-web-build.log`、`logs/eta-02-panel-render.log`。
  - `git diff --check`、`git diff --cached --check` 与 `node scripts/sync-doc-toc.mjs --check` 退出均为 0。开发自检按基线复核事务内授权、手机号防枚举、有效版本与持有状态的同快照读取，以及写接口幂等和冲突处理。
- **Unverified Items / Blockers** 浏览器端到端交互、用户实测、独立审查与批次验收待进行。开发阻塞为零。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/eta-02-api-ui` 提交 `1981b48f` / `e9fd49f9`，基线 `d745f024`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
  - **Low（非阻塞）** | `CourierWorkbenchPanel.vue:1059-1060`、`TripStopOrderPanel.vue:1123-1125` | `TripStopOrderPanel` 仅监听 `props.tripVersion` 自动刷新站序，同趟内继续扫码领件/回库/妥投后需点「刷新站序」可见新增未排站包裹，服务端已做版本校验无一致性风险。
- **复审结论**：`PASS`，准予合入（Reviewer 独立复跑 `node --test` 22/22、`npm run build`、`TripEtaMySqlTests` 5/5、`sync-doc-toc --check` 与 `git diff --check` 全绿）。

## 交接摘要 (UTF-8)

- **目标与基线** 在含 V18/V19 的基线上接通配送员站序、网点查件和收件人估时。网点和本人使用同一个有效估时查询，查询在通过资源授权后执行。已交付运单从有效 `delivery_result` 读取实际时间与去向。
- **前端行为** 配送员提交站序后立即重新读取。估时面板在可见且最近有操作的页面每 15 秒刷新，连续 60 秒无操作后暂停轮询，可手动刷新。跨日窗口两端分别显示北京时间日期。
- **下一步** 独立审查后在批次浏览器验收中，以配送员改序、网点查询及本人收件人为主链路，核对三个页面的刷新结果和跨日显示。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动** 无。实现选择包括沿用 V18 跳站语义（同一站序版本重算），以及将计算依据 `basis` 限于员工估时响应。
- **已晋升至工程规范的公开契约** 已同步 [核心接口目录](../../../docs/ENGINEERING.md#核心接口目录)并更新顶部行号。新增 `GET/POST /staff/delivery-trips/{tripId}/stop-orders` 和 `POST /staff/delivery-trips/{tripId}/stop-orders/skips` 的站序、版本与冲突契约，新增 `GET /staff/parcels/{parcelId}/route-estimate` 的员工响应，扩展 `GET /staff/parcels?waybillNo=…` 的 `parcelId`，以及 `GET /me/parcels/{parcelId}` 的 `eta`、`actualDelivery`。状态与锁序继续沿用既有工程规则。
