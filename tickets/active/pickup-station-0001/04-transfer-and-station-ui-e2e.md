# 04 转运司机/驿站站长工作台前端与 20/18/1/1 端到端验收

**所属 Spec** `pickup-station/0001`、`transfer-driver/0001`（链接：`../../docs/specs/pickup-station/0001-transfer-and-receiving.md`）

**状态** `merged`

**前置依赖 / Worktree** 基于已集成 ETA-02 与 PS-03 的 `ae6704c`，开发分支为 `codex/pickup-station-04-ui-e2e`。

## 必读范围（精准指针）

- **Spec**：`docs/specs/pickup-station/0001-transfer-and-receiving.md`（测试决定 L32–L51）、`docs/ROADMAP.md`（阶段 2 验收门槛 L81）
- **工程规范**：`docs/ENGINEERING.md`（L172–L208 自检与真实 MySQL / E2E 要求）

## 业务结果

1. 新增并接入调度分拨页、转运司机工作台（`web/src/TransferDriverWorkbench.vue`）、驿站站长/分拣员工作台（`web/src/PickupStationWorkbench.vue`）及收件人待自取信息联动展示。
2. 在独立 MySQL 8.4 + 前后端真实浏览器环境下跑通 ROADMAP 阶段 2 门槛闭环：实发 20 件、驿站批签 18 件、破损拒收 1 件（司机带回并网点收回）、缺件 1 件（待查无回交），并走通一票备货上架、收件人自取核销及改上门诉求登记。

## 验收场景

- [x] 真实浏览器端到端跑通 20/18/1/1 分拨对账、回库收回、备货自取核销与改上门诉求全链路，前后端构建与 MySQL 数据状态核对通过。

## 验收记录

- **Source Branch / Source Commit** 为 `codex/pickup-station-04-ui-e2e` / `36bfed70e13e0410f06afba7c16493044b2357ab`。
- **Changed Files** 包括 `web/src/App.vue`、`RecipientPage.vue`、`NetworkTransferPanel.vue`、`TransferDriverWorkbench.vue`、`PickupStationWorkbench.vue`、`TransferHandoverPanel.vue`、`stationApi.ts` 和共用样式。后端在 `delivery/.../pickupstation` 增加按岗位与单位查询交接中批次和按运单查询合格分拨候选。验收入口为 `scripts/test-pickup-station-e2e.ps1` 与 `web/tests/pickup-station.e2e.mjs`。
- **单元与构建** 在 `delivery/` 执行 `. ..\scripts\use-local-tools.ps1` 与 `.\mvnw.cmd -B '-Dtest=DraftGeneratorTests,MixedDestinationDraftTests,EtaDistributionTests' verify`，8 项单元测试及 Spring Boot 打包通过，退出 0。前端执行 `node --test tests/*.test.*` 和 `npm run build`，22 项测试、类型检查和生产构建均通过，退出 0。日志为 `logs/ps04-backend-unit-build.log`、`logs/ps04-frontend-tests.log` 和 `logs/ps04-frontend-build.log`。
- **真实 E2E** 安装 Playwright 到工作树本地工具目录 `npm install --prefix logs/ps04-tools playwright`，构建后执行 `./scripts/test-pickup-station-e2e.ps1 -MysqlBaseDir ./logs/mysql-8.4.13-winx64 -MysqlPort 33350`，退出 0。使用 Playwright Microsoft Edge、Vite 同源代理 `5514`、Spring Boot `8814`、全新本机 MySQL 8.4.13 实例 `33350`。实例以 `--default-time-zone=+08:00 --innodb-use-native-aio=OFF` 启动，浏览器脚本直接查询数据库确认配置。空库执行 20 条 Flyway 迁移至 V19。仅用 SQL 创建验收前置的合成员工绑定和自取约定，分拨及后续操作均由浏览器触发。所有员工写请求验证 CSRF 和 `Idempotency-Key`。日志为 `logs/ps04-browser-e2e.log`、`logs/ps04-spring.log`、`logs/ps04-vite.log` 和 `logs/ps04-native-mysql-error.log`。
  - 调度登记甲驿站与转运司机，连续扫码发布 20 件，发布后 20 件仍由网点保管。司机与操作员分别用回车扫码核对 20 件，实发落库后 20 件转入司机保管。
  - 到站后一次提交 18 件正常实收、1 件破损拒收、1 件缺件，甲站库存为 18 件。乙站看不到甲站批次。分拣员页面隐藏验收和站长专属扫码操作，分拣员持有效 CSRF 调验收接口返回 403，差异表无新增。
  - 司机确认带回破损实物，操作员扫码确认收回后批次结清。MySQL 实发、实收、实退分别为 20、18、1。缺件异常为 `OPEN`，最后交接保持为司机实发，缺件回交事件与回交引用均为零。
  - 分拣员上架第一票后焦点回到扫码框。收件人经真实 OTP 登录，详情同时显示 ETA 区域、待取和驿站名称地址快照。站长核销后库存由 18 减至 17，收件人刷新可见已领取，领取事件仅 1 条、保管转收件人、授权释放。
  - 站长给另一票上架后登记改上门诉求，生成 1 条本网点开放待办。MySQL 对比原自取约定、包裹版本、保管字段和授权字段，登记前后逐字段相同。
- **开发自检** 已核对实际差异与暂存范围。`git diff --check`、`node scripts/sync-doc-toc.mjs --check` 及 E2E 脚本语法检查退出 0。V18/V19、ETA 模块、`EtaPanel.vue` 与 `TripStopOrderPanel.vue` 均与基线一致。验收的 Spring Boot、Vite 与原生 MySQL 已停止。
- **Unverified Items / Blockers** 全量 `mvnw verify` 首轮在 `StationAuthorizationTests` 初始化出现临时密码登录 401，随后 Docker Desktop 资源耗尽，余下 Testcontainers 套件中断。将 Spring 测试上下文缓存限制到 1 后重试，Docker 仍卡在 Ryuk 的容器启动，本地保留 `logs/ps04-backend-verify.log` 和 `logs/ps04-backend-verify-retry.log`。该轮全量仍需在健康容器环境复跑。真实扫码枪、用户本人验收和独立审查待进行。

## Review 发现

- **审查者与基线**：Gemini 4 Hydrogen（只读独立审查 `codex/pickup-station-04-ui-e2e` 提交 `36bfed70` / `ad783fc6`，基线 `ae6704c0`）
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：无阻塞发现（核对增量只读权限、CSRF/Idempotency-Key、20/18/1/1 真实 Edge+MySQL E2E 证据、22/22 前端单测、`npm run build`、TOC 与 `git diff --check` 全绿；主干合入后待于健康容器环境复跑后端全量回归）。
- **复审结论**：`PASS`，已随阶段 2 全线收尾同步 `docs/ENGINEERING.md`、`docs/ROADMAP.md`、模块 Spec 状态及 `tickets/STATE.md` 后合入 `main`。

## 交接摘要 (UTF-8)

- **目标与基线** 为在 `ae6704c` 接入 PS-04 岗位操作与收件人自取联动，晋级证据为本票记录的真实浏览器和逐项落库断言。
- **操作约定** 司机与网点操作员或甲站长分别核对同一份清单，通过司机确认编号交接。提交端继续使用现有批次版本和服务端校验。分拨候选按选定的驿站扫码查询，发布事务复核可用性。
- **下一步** 由协调者安排独立审查和合并前全量容器回归，同步两个只读入口的接口目录。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动** 无业务规则偏差。实现补齐 `GET /staff/transfer-batches` 和 `GET /staff/transfer-batches/candidates?targetUnitId=&waybillNo=`。前者按岗位与原网点或目标驿站列交接中批次，后者仅网点调度可查本网点实际在站且约定该驿站自取的合格运单及版本。真实 E2E 因 Docker 故障改用隔离端口的 Windows 原生 MySQL，同样校验 MySQL 8.4、北京时间与 AIO 配置。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则** 无新增长期规则。两个公开只读接口由协调者在合并前同步至 `docs/ENGINEERING.md`。
