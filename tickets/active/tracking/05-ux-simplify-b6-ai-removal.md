# 05 体验精简返修 B6 + AI 客服移除（收尾批）

**所属 Spec** `tracking/0001`（收件人查件）、`tracking/0002`（已移除，见 ADR-049）；决策见 `docs/ARCHITECTURE.md` ADR-049。

**状态** `dev-complete`（待用户审查）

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

## Unverified Items / Blockers

- 全量 `mvnw verify` 未跑（STATE 规则：合入 main 后由协调者跑一次）。
- 真实模型评测不适用（AI 客服已整体移除）。
- 无阻塞。M5 自动授权暂缓、S10 司机兼岗不动（用户已拍板）。

## 交接摘要 (UTF-8)

- 用户审查本批（B6 + AI 移除 + B6-7）后决定合入；建议 PR 标题 `refactor(tracking): 移除 AI 客服，精简收件人查件与取件流程`。
- 合入后协调者跑全量 verify 与 `scripts/archive-batch.ps1` 归档清理。
- B6-6（给客服补失败原因码）已随 AI 移除取消，作废改动存于 stash@{0} 备查，无需恢复。
- E2E 可复用编排脚本在 gitignored `logs/run-ps04.ps1`（驿站）与 `logs/run-sr.ps1`（返站）。