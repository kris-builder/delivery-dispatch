# 92 共配网点作业界面最后收敛

**状态** `dev-complete`（仅 UI；独立审查、真实浏览器/后端闭环待协调者）

**前置 / Worktree** 基线 `6b737e9`（PR #60 后），`scope-20261231/ui-trim`，独立工作树。

## 本轮范围与差异

- 调度概览：修复通用 checkbox/radio 被全宽文本控件样式污染；待补分、待分配、请假未领正数显著；异常待办移到配送安排前，加入原有问题件页面跳转；全部在途/历史状态数量折叠但可见，今日入站/签收和各配送员负荷及指标下钻均保留。
- 运单：13 个状态和历史状态仍可筛选，改常驻侧栏为状态下拉；片区、有效发生量日期及请假筛选按需展开；保留搜索、分页、排序和筛选作用域。表保留运单/状态/片区负责人/保管方/更新时间，手机号、完整地址、交付凭证、事件与历史留在详情，增加明确负责人展示。勾选合法在站件才出现改派表单，保留原因、版本、结果与既有请求。
- 派费：去掉 Spring、XXL-JOB、旧现场演示/扣减造数话术，普通查询说明只查询/核差、确认后才补记；流水编号、原流水、来源事件、补记编号及备注折叠到核对记录。保留原字符串精度、配送员系统编号（不是工号）、全部历史类型、查询/分页/按日核差/二次确认与当日确认要求。
- 网点操作员：退出本人计件独立展示、查件/片区独立 Tab；保留扫码、补分与问题处理、实物交接三入口。单票异常/凭证精确核对在问题处理中折叠，按员工 ID 隔离组件；底层计件账和运单事实不删。
- 配送员：仅去除本人派费独立折叠面板；领件、签收/代收、凭证、受阻、普通与问题回库、批量/离线/重试等原工作台完整保留。
- 驿站：保留站长批签/差异和分拣员确认可取范围，扫码确认可取、六位码/人工核销优先；按运单/尾号/状态核对本站包裹折叠放末端，数量与分页仍可查，保留提交后刷新及焦点。修改 E2E 入口定位，原数据库/交接/重复核销断言不减。
- 固定负责人：本基线 StationQueryPanel 只读 regularWorker，StationQueries 读 area_duty，StationSchedulingController 只写请假/日替班；站点 Spec 明确常规责任更新属二期。协调者另行取得用户授权，独立分支实现最小固定责任设置；本票不修改 StationQueryPanel、后端/API/权限/数据或迁移，以避免交叉冲突。演练入口原有限制与 demo-only 控制不变。

## 证据

- **Source Branch / Source Commit**：`scope-20261231/ui-trim`；本票随源提交，最终 SHA 从 Git 读取。
- **Changed Files**：`web/src/{App,DispatchOverviewPanel,ParcelBoardPanel,PickupStationWorkbench,SettlementLedgerPanel,StaffParcelDetail}.vue`、`theme.css`；`web/tests/{batch4-separation,consoleWorkbench,settlementLedgerPanel,workbenchEntries}.test.mjs`、`pickup-station.e2e.mjs`；本票。
- **Tests / Test Results**：`npm ci --offline --no-audit --fund=false --fetch-retries=0` 退出 0；完整 `node --test tests/*.test.*`（PowerShell 展开路径）最终 64 通过、0 失败/跳过；`npm run build`（Vue TypeScript/Vite）退出 0；`node --check tests/pickup-station.e2e.mjs` 退出 0；`git diff --check` 退出 0。覆盖原子业务操作以及新增状态筛选、选择后改派、异常重排、角色限制/折叠、历史账目编号精度。初次旧测试按连续文本匹配编号失败，已改为核对默认折叠详情中两个独立精确值，最终全通过。
- **Unverified Items / Blockers**：未启 Docker、未执行真实 E2E/数据库或新截图实测；仅编译与 Node/SSR/模拟请求断言。继续由协调者单独渲染与实际浏览器验收。应用后端、权限、历史数据无差异，本票不宣称生产。无 push/merge。

## 独立审查返修

- 审查发现：`其他筛选` 折叠时，已选发生量但未录日期会把 required 日期输入藏住，原生验证阻止搜索且无法定位输入。将发生日期（有效入站/实际签收）放回主筛选栏：只要启用发生量便始终可见、可填，保持北京时间和业务日期请求契约；程序触发筛选也拦截空日期并显示提示，避免静默丢失筛选。
- 保留紧凑 16px checkbox 图标，通过 36px 标签扩大点击范围，并维持原授权/禁用与行点击隔离。
- 返修回归验证：SSR 确认 required 日期在折叠区之外；空日期无请求，填入日期后真实请求参数匹配 `activity=DELIVERED&businessDate=2026-12-31`。已有历史状态、选择改派等回归仍通过。
- 同一完整 frontend Node 命令最终 65/65，0 失败、0 跳过；`npm run build` 与驿站 E2E 脚本语法、`git diff --check` 均退出 0。未启动 Docker/真实 E2E，待协调者独立复审。本次返修提交同时包含记录，不修改后端或权限。

## 2026-12-31 集成验收

- Integration Branch: `scope-20261231/integration`；应用、测试及源票据的验证提交 `03f37de81f3f66b6b362d821f7cdfad0699fae43`。独立复查通过，整合保留 `cherry-pick -x` 来源。
- 集成离线：Node 66/66（14 个测试文件），`npm ci --offline`、`npm run build`（Vue 类型检查与 Vite）、6 个改动 MJS 的 `node --check`、文档 TOC 校验、`git diff --check` 均通过。Corretto 21 / Maven 3.9.16 离线 11 个非容器测试类、28/28，101 个生产源码和 64 个测试源码编译通过。
- 使用独立合成 API 的当前实际前端浏览器渲染验收，已确认调度概览、运单、派费、固定负责人编辑入口、操作员、配送员与驿站显示；非真实数据库 E2E。
- `AreaFixedOwnerHttpTests` 仅编译；全量真实 MySQL/Redis、Compose 与浏览器闭环未运行。本机 Docker 未启动。用户尚未批准本轮远程 CI，PR/合并均待确认，不标记 batch-verified。
