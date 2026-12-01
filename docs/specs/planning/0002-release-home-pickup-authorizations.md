# 0002 发布网点直派清单与逐票领件授权

Status: batch-verified

## 业务结果与依赖

网点调度在现有配送草案中选中一票或多票已经安排给配送员的上门件，确认发布后可核对本次实际获授权的运单、领件人、发布时间和版本。实物保管仍留在网点，实际扫码领件才转移保管责任。

- 基线为 Batch 01 已合入主线的 `2d1af77`。复用 [Planning 0001](0001-area-pickup-plan.md) 的真草案、Fulfillment 11A 的已确认 HOME 候选和现有员工、班次校验。
- 依据 [领件清单版本](../../MODULES.md#领件清单的版本)、[发布事务及交接](../../ARCHITECTURE.md#计划发布与交接一致性)、[接口规范](../../ENGINEERING.md#restful-api-接口规范) 和 [数据归属](../../DATABASE.md#计划现行授权趟次与交接)。
- 本票交付首次发布及其精确重试。撤销、直接改派、实际扫码领件、分拨与非 HOME 去向由各自后续路径接续。

## 决策与执行计划

1. 使用现有员工认证、草案页面和真实 MySQL 测试入口。为 `POST /api/v1/staff/delivery-plans/{planId}/releases` 写首个失败场景，验证同批已安排、未安排与留站件中只有明确选中且合格的逐票记录获得授权。
2. 输入带 `Idempotency-Key`、草案 `expectedVersion` 及明确选中的 `items`（每项含字符串 `parcelId` 和 `expectedParcelVersion`）。服务端从草案取拟领件人和预期约定版本。从已认证会话取得员工与网点。按草案行及包裹 ID 的稳定顺序锁定并复核班次、拟领件人资格、包裹版本、有效实收、在站保管、健康状态、现行已确认 HOME 约定及授权。任何选中件冲突时返回对应运单的 `409` 并整批回滚。空选、重复 ID 或不合法的入参明确拒绝。
3. 计划模块保存发布单和选中明细；履约持有现行逐票授权和发布事件。一次 MySQL 事务提交发布及其明细、授权、事件和幂等回执。使用单包裹唯一授权槽位防止重复授权。提交后提升草案版本，剩余草案仍可安排。相同操作者、动作、键及同义输入返回原响应，不重复写入；同键请求变化按现有幂等错误处理。回放先验证当前身份和资源访问权。
4. Vue 草案页允许调度选择合格件确认发布，显示逐票结果与冲突；超时、结果未知时保留请求键以重试，同一请求成功后刷新草案版本。沿用现有页面、客户端和接口表示。禁止把草案的拟领件人直接当现行授权。
5. Flyway 使用 `V13_1`，在当前主线 `V13` 后演进，避让尚未合入的 Identity `V14`。保留既有迁移，验空库及带旧草案的真实 MySQL 升级。

Antigravity Gemini 4 Neon 的只读方案质疑确认了两个容易漏测的场景。不同草案可以选中重叠包裹，发布要按同一包裹锁顺序串行；相同幂等键的回放要在当前资源授权通过后、草案版本校验前完成。同时核对约定独立变化和班次有效期，授权截止于该班次结束。现有草案保存时校验约定，但旧 `plan_item` 没有持久化约定快照。迁移保留旧草案的重开与调整；缺少约定快照的票件须重新生成草案后发布，不把当前约定追认成当时约定。新增草案保存实际观察到的约定版本。

## 验收

- 本站调度发布两票中的明确选中件，逐票查询发布结果及数据库，确认只建立选中件授权，包裹实物事实不变。发布时间在页面、HTTP `+08:00`、MySQL `DATETIME` 一致，按北京时间测试。
- 过期基线、留站、未安排、约定变化、已不在站或已有授权，拒绝并核对整批零新增。其他网点调度、操作员和配送员不能发布。
- 精确重试仍只产生一次发布和授权。并发同版本发布最多一个成功，第二笔获冲突或同键重放。检查数据库中的发布、授权、事件和回执一致。
- 跑受影响的 Planning 与履约回归、真实 MySQL 迁移、Vue 类型检查和构建，及现有草案页发布的核心浏览器路径。记录实际命令、结果、未验证事项和提交。

## 交接证据

- **Source Branch**　`codex/planning-0001`，工作树 `C:/Users/L/.codex/worktrees/4614/delivery-dispatch`，基线 `2d1af7773bbae030b9ea4ed88d5ca4a4d556ba2e`。
- **Source Commit**　`6efe3ceceaed9f21337f4137039cb2460def0d01`。
- **Changed Files**　Planning 的 `DraftPlanController`、`DraftReleases`、`DraftPlanStore` 和 `DraftPlans`，履约的 `HomeStagingCandidates` 和 `HomePickupAuthorizations`，共用的 `OperationReceipts` 和调用它的入站写入口，Station 的 `StationQueries`，Flyway `V13_1`，员工入口与配送草案页，以及对应 Java 和 Vue 回归测试。
- **发布契约**　成功和精确重放均返回 HTTP `200`，响应含 `releaseId`、`planId`、`planVersion`、`publishedAt`、`validUntil` 和逐票 `items`。每票含 `parcelId`、`waybillNo`、`authorizedWorkerId` 和 `authorizedWorkerName`。ID 和版本使用十进制字符串，时间带 `+08:00`。批量输入顺序不影响请求同义判断。当前会话及本站草案访问通过后才读取原回执。草案版本冲突、逐票冲突和同键变更均返回 `409`，逐票冲突包含对应运单号。
- **11A 复核**　发布沿用候选读取的同批有效实收、本站包裹与在站保管、无有效隔离、有效本站片区且已分区、当前确认 `HOME` 约定条件。在包裹主键锁后再次校验包裹及约定快照和现行授权槽位。Station 在写事务内核对当前班次时间和在岗资格，授权截止于班次结束。
- **Tests**　在 `delivery/` 使用 JDK 21 和 Testcontainers MySQL 8.4.13。Maven 公共参数为 `./mvnw.cmd -o '-Daether.syncContext.named.factory=rwlock-local' '-Dmaven.repo.local=E:/delivery-dispatch/.archive/toolchain/maven-repository' -B -ntp '-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1'`。
- **Test Results**　附加 `'-Dtest=DraftPlanHttpTests#releasesOnlyTheSelectedAssignedParcelWithoutChangingCustody' test`，基线发布请求实测 `403`，加入发布入口后同一场景 1 项通过。附加 `'-Dtest=DraftPlanHttpTests,DraftAdjustmentHttpTests,InboundReceiptTests,InboundMigrationTests' verify`，52 项通过。覆盖显式选票、保管不变、留站及未安排、约定或包裹版本变化、实收失效、片区和在岗资格、班次过期、当前会话及岗位访问、三类并发和第二票事件写入失败的整批回滚。空库迁移到 `13.1`，带已确认约定和旧草案的 V13 库单步升级到 `13.1` 后可以打开和调整旧草案，发布被缺快照规则拒绝。
- **全量验证**　使用相同 Maven 公共参数执行 `verify`，90 项通过，失败、错误、跳过均为 0。后端打包成功。以原票和暂存变更对照审查权限、锁顺序、回滚、迁移及页面入口，暂存检查通过。
- **前端**　在 `web/` 使用 Node 24 执行 `node --test tests/*.test.*` 和 `npm.cmd run build`，5 项测试及 Vue 类型检查、Vite 构建通过。发布重试测试在实现前因发布入口缺失失败，实现在同一键与同一选票内容上通过。
- **浏览器实测**　以独立 MySQL 8.4.13 和构建产物运行。调度从员工首页进入草案页，生成两份双票草案。在草案 2 仅选 `000000902101`，模拟 HTTP 成功提交后浏览器丢失响应，页面提示待确认。重试请求的键和内容一致，服务端两次均返回同一发布单，页面显示陈立和草案版本 1。草案 1 再选该运单收到 `409`，页面显示对应运单及已有授权，版本仍为 0。MySQL 的发布单、明细、授权、发布事件、回执各一条，两票发布前后的 `IN_STATION / NETWORK` 保管事实及包裹版本一致。接口发布时间 `2026-11-30T20:53:53.009954+08:00`，页面显示北京时间 `20:53`，MySQL `DATETIME(6)` 为 `2026-11-30 20:53:53.009954`。授权截止为同一班次的北京时间 `22:51:45`。
- **Unverified Items**　用户本人验收待进行，实际扫码领件与撤销和重新发布另行交付。
- **Blockers**　无。

### 批次验收与复盘

- **Integration Branch**　`codex/batch-02-home-release`。
- **Integration Commit**　`6efe3ceceaed9f21337f4137039cb2460def0d01`。从主线 `2d1af77` 快进，受测代码与模块验证提交一致。
- **Integration Tests**　总管核对实际 Diff、90 项通过的 Surefire 报告、前端测试和构建命令输出，以及浏览器响应与 MySQL 落库证据。覆盖选中范围、原授权不转移保管、同键重试、并发竞争和整批回滚。复用同一代码提交的证据。根工作树另一处 `App.vue` 本地改动与配送草案入口修改位于不同代码区域。
- **流程复盘**　参考 GSD Core 的 Discuss、Plan、Execute、Verify、Ship。新增本票承载决策、计划和证据。Neon 单独质疑跨草案锁顺序、重试校验顺序和约定漂移。Codex 保持单一写入者，用失败用例固定验收，再完成实现和测试。预审与基线核查可并行，接口与事务执行串行。

- **PR**　[#16](https://github.com/kris-builder/delivery-dispatch/pull/16)，头提交 `bc63544`，已推送并创建，尚未合并。
- **合并门槛**　GitHub 显示可合并，但未返回 CI 运行、提交状态或提交审查记录。正常合并调用被自动审批拒绝，理由是缺少这些远程门槛证据。保留主线和 PR，待补齐可核验的门槛后再处理。
- **Token 证据**　Planning Codex 的首次请求 26,867 输入 Token，工作轮共 92 次请求，累计输入 11,729,839、缓存输入 11,551,488、输出 37,846，其中推理 7,536。Antigravity 研究的提供方日志无可核验的 Token 数据。
