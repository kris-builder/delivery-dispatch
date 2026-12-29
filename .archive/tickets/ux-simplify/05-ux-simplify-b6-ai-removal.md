# 05 体验精简返修 B6 + AI 客服移除（收尾批）

**所属 Spec** `tracking/0001`（收件人查件）、`tracking/0002`（已移除，见 ADR-049）；决策见 `docs/ARCHITECTURE.md` ADR-049。

**状态** `merged`（PR #55 · Merge Commit `128cbdf`）

**前置依赖 / Worktree** 基线 B5（`d21eee9`，分支 `refactor/ux-simplify-eta-removal`）；工作树 `E:\delivery-dispatch-worktrees\ux-simplify`。main 未触碰。

## 业务结果

按用户审查 B1–B5 的 7 项发现集中返修（B6），随后按新任务单整体移除 AI 客服、保留收件人查件 H5（查件/取件码/业务联系/签收凭证），偏好主动修改表单退役。

- **B6-1** 统一必须上门：去包干例外、终态守卫，手工与自动分拨均拦截（`PREFERENCE_HOME_ONLY` 409）。
- **B6-2** 回库旧请求防误退：无明细标识且同趟多领件时拒绝默认最新领件。
- **B6-3** 入库批次自动定位改后端单查 `GET /staff/inbound-batches/locate`（替代前端逐批下载比对）。
- **B6-4** 业务联系合并进收件人详情 `businessContact`，随详情刷新（修保管方变化联系过期）。
- **B6-5** 批量留仓/网络重试：组件卸载停止后续提交、保留未确认结果、授权撤销按真实状态反馈（前端 +4 用例）。
- **B6-8** `V35ToV37UpgradeTests`：V35 存量升级 V37 后包裹/负责人/交接/签收凭证/派费 4.50 保全，ETA 三表与三死列确认删除；STATE 基线 V36→V37；投柜/商铺无实现文档清理。
- **AI 移除 1–5**：查件脱离 AI（`RecipientBusinessContacts` + `RecipientContactProperties`，热线 `delivery.recipient-contact.service-hotline`）→ 删 Java 客服链路（6 主代码 + 2 测试 + 夹具，Sentinel 资源 6→5）→ 删前端聊天（AiChatPanel/recipientSupportApi/supportStream）→ 删 `ai-agent-service/`（24 文件）与部署/CI/冒烟同步（四服务 mysql/redis/backend/web）→ 偏好表单退役（`PUT /recipient/preferences` 退役，homeOnly 只读回显，保留分拨拦截规则与列）。
- **B6-7** 驿站/返站 E2E 修复：三页签/折叠导航/徽章断言/派费独立视图适配，清理客服 SSE 步骤改验 `tel:` 业务联系入口。
- **文档同步**：README/STATE/ARCHITECTURE（ADR-049）/MODULES/PROJECT/ROADMAP/ENGINEERING 及 tracking、identity 规格；AI 契约票与 compose 票标注 AI 部分作废。

## 提交链（Source Branch `refactor/ux-simplify-eta-removal`）

B6-1 `0b1a446` → B6-2 `4fed3db` → B6-3 `574277e` → B6-4 `57a2aec` → 六码文档 `f973fd7` → B6-5 `21848af` → B6-8 `37d0f92` → 查件脱离 AI `3ed88cb` → 删 Java 客服 `2c4727e` → 删前端客服 `a4edce1` → 删 ai-agent-service/部署 CI `2da270d` → 偏好退役 `52e9d30` → 文档 ADR-049 `63ccd57` → B6-7 E2E `a3121c5`。各提交可独立 Git 回退；V36/V37 为前向迁移，DB 不随 Git 回退（升级保全已验证）。

## 最终验收记录（A–E，2026-12-29）

- **A 独立启动**：隔离 Compose 冒烟通过（`demo.ps1 -Action Smoke`，随机项目自清理）——四服务 healthy、无 AI 服务与配置、空库迁移 0 行、经 nginx 员工造数 8 票、收件人 OTP 登录查件 200，详情含实际交接与 `businessContact`；浏览器 E2E `pageErrors=[]`，无客服请求与入口。
- **B 签收与派费**：Java 定向回归覆盖本人/家人签收、凭证、费率合计 4.50（IndustryAlignment/DeliveryProof/SettlementAutoAccrual）；`V35ToV37UpgradeTests` 2/2 存量保全。
- **C 驿站链路**：`pickup-station.e2e.mjs` 真实 Edge + MySQL 8.4 + Spring Boot 全栈 PASS——转运交接/实收/上架/收件人查码/核销后已领取、库存减一、保管转收件人并释放授权、乙站隔离与分拣员 403。
- **D 异常链路**：`station-return.e2e.mjs` PASS（四角色 + 外网点操作员，390/1366/1440 三视口）——失败仍配送员持有、网点扫码收回、同键重放/改体 409/新键重复 409、跨网点 404；上门限制对手工与自动分拨生效（TransferBatch/TransferReceiving 测试）；普通回库当天复领（CourierLoadReturn）。
- **E 回归**：Java 定向 14 类 **91/91**（JDK21 + 真实 MySQL Testcontainers，BUILD SUCCESS 04:24）；前端 **72/72** + vue-tsc/vite 构建通过；`sync-doc-toc.mjs --check` 通过；`git diff --check` 通过；两条浏览器 E2E 实跑 PASS。

## 末轮返修 R1–R6（2026-12-29，审查 5252559 后）

只改任务单 6 问，复用现有实现与仍适用证据，未动 main / 未跟踪 `logs/` / stash；不恢复 AI、ETA、偏好编辑、手动关趟，不做新功能。

- **R1 留仓超时保住原请求**：待确认项按领件明细 `tripParcelId`（缺省 `parcelId`）锁定并退出普通勾选，全选/单票/再次批量均跳过，仅原键查证或重试；`priorUnsettled` 按同一键合并避免同票多次实领互相覆盖；查证/重试成功或失败后 `refreshDeferSummary()` 即时更新汇总；模板勾选禁用并加「留仓待确认」标识。回归直接操作 `toggleBatchItem`/`toggleSelectAllVisible` 勾选 handler，核对 A、B 各发一次、原 A 原键可查证、同键重试复用原键（服务端幂等保证最多一条交接）。
- **R2 卸载停止连续扫码**：`processQueue` 起始与循环加 `disposed` 守卫，领件/回库请求信号并入 `operationController.signal`，成功 await 后与 catch 内均在 `disposed` 时返回，迟到响应不发下一票、不刷新新页面；已发出请求不假定已回滚。领件、回库两模式各补一回归（A 未返回再扫 B、卸载、放行 A 响应，断言 B 不发送且无卸载后刷新）。
- **R3 回库成功与能否再领分离**：`formatLoadReturnOutcome` 普通回库仅在 `authorizationRestored===true` 时承诺当天可再领（USED/未恢复→「已交回网点 · 待网点处理」）；留仓 `authorizationRestored` 恒 false，改以 `authorizationStatus==='ACTIVE'` 且 `earliestPickupDate` 判定明日再派并展示最早再领日，缺依据只显示已交回待网点处理；REVOKED 统一交网点。批量绿色徽标 `deferBadgeLabel` 随文案区分（不再一律「已交回明日再派」），汇总前缀改中性「批量留仓已交回」。单票/批量/查证/重试同口径。测 ACTIVE/USED/REVOKED/重复回执（后端语义参照 `CourierLoadReturnHttpTests`：普通回库非排班日/请假返回 USED+restored=false 且复领 403）。
- **R4 过期取件码从已开页面消失**：后端 `StationPickupCodes.Credential` 增加真实 `expiresAt = readyAt + 配置 TTL`（不写死 72h），随查码接口返回；前端 `RecipientPage` 以 `pickupExpired` 门控 `visiblePickup`，按 `expiresAt` 排定定时器到期清码，查码 409/失效清除旧码与复制入口降级人工核验（模板既有兜底），同票刷新不复活旧码，卸载清定时器。测前导零、停留跨截止自动清码、同票刷新不复活、409 降级与重新备货重查。
- **R5 现场演示脚本补齐验收 B/C**：`live-batch.e2e.mjs` 删 LLM 配置与 `exec ai` 旧检查，保留项目/卷/实例/端口隔离检查，改 `compose config --services` 断言四服务（mysql/redis/backend/web）；时间轴陈旧断言「家人代收」改「已签收」（家人代收在 outcome-panel 校验）。`refinement-abc.e2e.mjs` 删「签收凭证预览」图片等待，改跟随实际「查看签收凭证」链接：本人 GET 200 且字节与上传样例完全一致、他人同链接 404，保留三票实收/家人代收/三笔派费合计 4.50；操作员「刷新批次」定位收敛到 `#op-scan` 入库区（消除与驿站交接区歧义）；完整跑通 A/B/C。`pickup-station.e2e.mjs` 主场景从收件人页读六位码原样填站长核销框提交、不勾人工核验，刷新确认旧码消失、重复核销被拒（包裹离站 404）且仅一条交接；人工核验保留独立用例（`MANUAL_WAYBILL_PHONE`）；不输出真实取件码。
- **R6 联系电话兜底配置化**：`application.yaml` 与 `RecipientContactProperties` 默认改空（去固定 400-800-0101），兜底仅用明确配置号码，无可靠号码 `businessPhone` 为空→前端 `contact` 计算属性隐藏拨号链接；`compose.demo.yaml` 透传 `RECIPIENT_CONTACT_SERVICE_HOTLINE`；`scripts/demo.ps1` 演示配置显式写入合成热线（仅演示），`.env.example` 标注合成号码仅演示。验证有效保管方电话原样展示、无号码且无兜底不返回拨号号码、自定义热线透传三态。

### 末轮验证证据（分类）

- **组件模拟（前端单测）**：`node --test tests/*.test.*` **79/79**（courierWorkbench 24：R1×2、R2×2、R3 徽标×1 + R3 口径用例重写；batch3 7：R4×2）；`npm run build`（vue-tsc --noEmit + vite）通过。
- **Java 定向**：`mvnw -B -ntp -Duser.timezone=Asia/Shanghai -Dtest=IndustryAlignmentTests,PickupCodeTtlAndProofTests -DfailIfNoTests=false test`（JDK21 + 真实 MySQL Testcontainers）**9/9 BUILD SUCCESS**——R4 `expiresAt=readyAt+72h`、过期 `forAuthorizedParcel` 空；R6 有效号码/无号码/自定义热线透传。
- **浏览器实测（Microsoft Edge）**：
  - `pickup-station.e2e.mjs`（`logs/run-ps04.ps1`，fresh MySQL 8.4 `dd-ps04-probe:33349` + 原生 Spring jar:8814 + Vite:5514）**PASS**——凭码核销、刷新旧码消失、重复核销 404 且仅一条交接、人工核验独立用例、改上门逐字段快照。
  - `station-return.e2e.mjs`（`logs/run-sr.ps1`，Compose `delivery-interview-uxslim`:5519）**PASS**——四角色 + 外网点操作员、390/1366/1440 三视口、`tel:` 业务联系入口（演示合成热线）。
  - `live-batch.e2e.mjs`（同一保留栈）**PASS**——四服务 `config --services` 校验、两批 signed 3/3、closure 409→200、家人代收可见、3 计件 3 派费 4.50。
  - `refinement-abc.e2e.mjs`（同一保留栈）**A/B/C 全 PASS**——A 凭证链接本人 200 字节一致/他人 404 + 3 计件 3 派费 4.50；B 失败→返站 2 派费 3.00、重复返站 409 仅一条收回；C Outbox 暂停/恢复/重投幂等 `DONE`、派费 1.50 不重复。
- **复用仍适用证据**：无 AI 冒烟、V35→V37 升级保全沿用最终验收 A–E（本批未触及其链路）；返站验证按 R6 影响范围复跑 PASS。

### 末轮 Unverified Items

- 全量 `mvnw verify` 未跑（合入 main 后由协调者跑一次）。
- 取件码自然过期（停留真实跨过 72h）以组件模拟定时器 + 后端过期判定覆盖，未做真实 72h 等待。
- 无阻塞。

## 最终收尾 R7（基线 3c94571，仅三项，禁止扩大重构）

- **R7-1 重复回库/留仓缺本人资格依据用中性提示**：`formatLoadReturnOutcome` 重复回执（`ALREADY_LOAD_RETURNED`，`authorizationRestored` 恒 false）不再凭 `ACTIVE` 承诺本人当天可再领或明日再派——`ACTIVE` 可能已改派他人（见 `CourierLoadReturnHttpTests` 改派用例：授权转 Liu 置 ACTIVE，Chen 回库 restored=false、复领 403）。重复普通回库统一「已回库（未出库 · 重复复扫未重复扣减）」，重复留仓统一「已交回网点 · 待网点处理（重复提交未重复扣减）」；首次回库仍按 restored（普通）/ ACTIVE+最早再领日（留仓）判定。补改派后重复扫码组件回归（扫码历史不承诺当天可再领）与改派首次/重复回执 helper 断言。
- **R7-2 待确认留仓锁定项不参与全选数量**：新增统一可选列表 `selectableItems = visibleEligibleItems.filter(!isDeferPending)`，`eligibleIdSet`、`allVisibleSelected` 上限、`toggleSelectAllVisible` 全选/取消、批量提交 picked、模板「全选当前可操作（N 件）」计数与全选禁用态全部以 `selectableItems` 为准。锁定项不再计入全选上限，存在锁定项时全选可达「已全选」并能再次取消。补连续两次全选（含锁定项）与全部锁定（无可选项、全选不选中）回归。
- **R7-3 删除失效 closure 日志**：`live-batch.e2e.mjs` 成功日志去掉已不存在的「closure 409 then 200」（手动关趟已移除），保留 signed 3/3、家人代收可见、3 计件 3 派费。

### R7 验证证据

- **组件模拟**：`node --test tests/*.test.*` **82/82**（courierWorkbench 28：新增 R7-1 改派重复扫码 ×1、R7-2 连续两次全选 ×1、R7-2 全部锁定 ×1，R3 口径用例补改派首次/重复断言）；`npm run build` 通过；`git diff --check` 通过。
- **浏览器实测（Edge）**：`live-batch.e2e.mjs`（Compose `delivery-interview-uxslim`:5519，`logs/run-sr.ps1` 起栈）**PASS**——两批 signed 3/3、家人代收可见、3 计件 3 派费 4.50，日志无 closure；`station-return.e2e.mjs` 同栈 **PASS**（起栈回归）。首次 live-batch 收件人登录响应偶发 15s 超时，重跑即 PASS（时序 flake，与 R7 改动无关）。
- R7 仅前端文案/交互与日志改动，未触及后端，Java 定向与其余 E2E 沿用末轮证据；全量验证待合入后执行。

## Unverified Items / Blockers

- 全量 `mvnw verify` 未跑（STATE 规则：合入 main 后由协调者跑一次）。
- 真实模型评测不适用（AI 客服已整体移除）。
- 无阻塞。M5 自动授权暂缓、S10 司机兼岗不动（用户已拍板）。

## 交接摘要 (UTF-8)

- 用户审查本批（B6 + AI 移除 + B6-7）后决定合入；建议 PR 标题 `refactor(tracking): 移除 AI 客服，精简收件人查件与取件流程`。
- 合入后协调者跑全量 verify 与 `scripts/archive-batch.ps1` 归档清理。
- B6-6（给客服补失败原因码）已随 AI 移除取消，作废改动存于 stash@{0} 备查，无需恢复。
- E2E 可复用编排脚本在 gitignored `logs/run-ps04.ps1`（驿站）与 `logs/run-sr.ps1`（返站）。