# 93 共配网点 B2B 界面视觉预览

**状态** `dev-complete`（预览分支，截图与用户视觉选择待协调者；不代表合并或上线）

**前置 / Worktree** `2fefd39`，`scope-20261231/ui-design`，独立预览工作树；未修改集成分支。

## 界面设计方向

- 桌面：216px 固定导航轨，深色品牌/业务组/当前项；右侧白色紧凑上下文栏，演示提示仅在演示模式显示；主内容使用剩余窗口宽度。窄桌面/移动降级为可横向滚动的业务导航，所有入口、权限与事件保持。
- 概览：五个既有数字（待补分、待分配、请假未领、有效入站、实际签收）在宽屏一行；正数待安排高亮，今日签收强调完成态。异常卡优先、配送员负荷在宽屏并列，窄屏上下叠放；保留逐票核对、时间、保管方、下一步、所有指标下钻、自动刷新及详情重试。历史状态数量仍可展开。无新增指标、图表、假事实或后端查询。
- 运单：统一白色信息卡、过滤栏、表头/行距、状态/保管/负责人；历史筛选和日期必填仍可访问。宽屏详情侧栏、中窄屏抽屉、窄手机底部详情；保留原键盘、勾选、改派、原始事件和凭证。
- 派费：统一汇总卡、过滤栏、表格和漏账操作的视觉节奏，保留真实数字精度、查询/核差、历史审计详情和二次确认。固定负责人、当日出勤、地址规则按可用卡片宽度重新排版，所有原写入口、受限角色与字段原样保留。
- 移动：桌面手机预览改为轻量 430px 工作卡、真手机使用动态视口；更短的 appbar、底部任务切换，配送员四个既有负荷数字紧凑排列、扫码区优先、退回/凭证/异常等动作保留。驿站扫码与核销按钮放大、核对保持折叠。未增减任何业务能力。

## 证据与边界

- **Source Branch / Source Commit**：`scope-20261231/ui-design`；本票随源提交，最终 SHA 从 Git 获取。
- **Changed Files**：`web/src/App.vue`、`DispatchOverviewPanel.vue`、`ParcelBoardPanel.vue`、`SettlementLedgerPanel.vue`、`StationQueryPanel.vue`、`AreaRulePanel.vue`、`CourierWorkbenchPanel.vue`、`PickupStationWorkbench.vue`、`theme.css`，本票。除布局、文案和样式、响应式详情阈值外无业务算法变化。
- **Tests / Test Results**：`npm ci --offline --no-audit --fund=false --fetch-retries=0` 退出 0；完整 `node --test tests/*.test.*`（PowerShell 展开路径）66/66 通过，0 失败/跳过；`npm run build`（vue-tsc 和 Vite）退出 0；`git diff --check` 退出 0。原固定责任、地址分区、操作权限、扫码/补分/交接、改派、财务和凭证等合成数据测试均未减弱。
- **Unverified Items / Blockers**：本票未运行 Docker、真实 HTTP E2E 或截图；协调者将用 Edge 打开实际 Vue 构建与同一合成 API 验证 1440/430 视口效果，截图不能视作真实业务或生产数据。用户确认视觉方向后才接续集成。无后端/API/数据库/迁移/安全代码改动，无推送或合并。
