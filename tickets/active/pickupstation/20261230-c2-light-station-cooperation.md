# 20261230-C2 驿站轻协作与退役顾客诉求／GEO 点位接口

**状态** `dev-complete`（真实库与浏览器闭环留待批次验收）

**前置依赖 / Worktree** `eca036e`（已集成 A/B），`E:/delivery-scope-station`，`scope-20261230/station`。两条独立的 B Review 修复先行提交 `b37df43`/`0821ac2`，不属于 C2。

## 业务结果

- 驿站只面向实物收货交接、交接差异、确认可取、取件核销；取消货架字段、改上门请求作业和库存中的对应展示。
- 保留 `/shelvings` API 与内部 `STATION_PICKUP_READY` 履约事实，UI 命名「确认可取」，旧客户端可继续提交可选 `shelf`（旧操作哈希、重放及既有 `pickup_reference` 不变），新 UI 只提交运单。库存不再投影货架与 `homeRequested`；保持运单/手机号尾号查实物、本站权限、实收后 READY、六位码生成及有效期/尝试限制、人工运单＋手机号核验、实物交接并释放授权。
- 删除 `/home-delivery-requests` 写入口及服务写分支。历史 `HOME_DELIVERY_REQUESTED` exception/action 原状态和证据不改不删，授权员工 trace 仍可读并明确历史原状态（已停止新增，非伪造解决）；仅 `WaybillLookup.UNASSIGNED` 排除该退役 kind，避免历史 OPEN 误阻碍待分配统计。其他 OPEN 异常条件及实物处置保持。
- 全仓调用核查：GEO 查询与围栏仅有单独控制器、原专用测试和历史 V24 坐标迁移，没有运行时业务/前端调用。删除 `PickupPointGeoController` 与其近邻、围栏查询，测试改为验证无映射；保留原坐标字段及迁移约束测试，不触碰 A 的地址规则。
- 未删除驿站登记/花名册、交接差异、损坏处理、正常退回、受阻重试或签名上游拦截；未添加迁移、未改变历史数据。

## 验收记录

- **Source Branch / Source Commit**：`scope-20261230/station / cc0477667f09efaf9af3a03d14fbddbe1ca7ac4e`（C2 仅此实现提交，15 个文件；完整 `git show --name-status cc04776`）。
- **Changed Files**：`StationPickups`、`StationPickupController`、`WaybillLookup`、`ContractedStations` 注释、删除 `PickupPointGeoController`；`PickupStationWorkbench.vue`、`ParcelTracePanel.vue`、`StaffParcelDetail.vue`、`parcelBoard.ts`；真实库、MockMvc、Node、浏览器回归。
- **Tests / Test Results**：
  - Java 21 + 已安装 Maven 3.10.1：`mvn -B -o -f delivery/pom.xml -Dtest=StationScopeContractTests,RecipientRetirementSecurityTests,ProdSafetyCheckTests test` 退出 0，编译 99 生产、61 测试源，10/10 通过。新增 3 例轻量 MVC（mock service，非数据库）：旧顾客写路由 404、旧 GEO 类不存在、READY 兼容旧货架参数、前导零取件码和人工核验。
  - `npm run build` 退出 0；`node --test tests/consoleWorkbench.test.mjs tests/recipient-retirement.test.mjs tests/batch3-consolidation.test.mjs` 退出 0，23/23；`node --check tests/pickup-station.e2e.mjs` 退出 0。
  - 本机 Edge 无头打开已编译的员工站长入口，合成 session/inventory API 提供两票（RECEIVED/READY），真实渲染实物库存、确认可取及核销，无货架/改上门按钮。退出 0（不是实际 DB 登陆或真实实物验收）。
  - `git diff --check` 通过；历史 Flyway 文件无差异。
- **Unverified Items / Blockers**：按批次要求不启动 Docker/全套集成。真实 MySQL 改造后的 `StationPickupClosureHttpTests`（旧路由不写、历史 OPEN trace、实物核销）、`HomePickupReassignmentHttpTests`（历史请求不遮蔽待分配件）、`AreaRuleHttpTests`（旧 GEO 无映射）及既有取件码 TTL/并发/真实收件交接回归仅编译；`pickup-station.e2e.mjs` 真实环境待跑。历史迁移无改动，但非真实升级验证。

## Review / Integration

- 自检：保留原锁序、处理权与 READY/实收事实，未改交接/退回/损坏/拦截写入逻辑；仅删除顾客改上门新增分支。不得因该变更把原状态改成已解决或清理历史证据。
- **Integration Branch / Commit / Tests** 由主协调者填写；推荐独立 MySQL 库跑上述三类实测与取件码 TTL/并发/实际转运收件回归。
- **共同文件**：C1/其他批次如修改 `WaybillLookup` 或 `StaffParcelDetail.vue`、`consoleWorkbench.test.mjs`，合并时保留不同业务语义。

## 需晋升文档（集成协调者）

- 更新 PROJECT、ROADMAP、MODULES、README、STATE 与相关 station/pickup-station/fulfillment Spec：确认可取替代上架备货产品名，改上门顾客诉求退役但历史记录保留，删除 GEO 查询/围栏现行契约，V24 历史坐标保留；不得触发新增寻址/ETA。
- ENGINEERING/ARCHITECTURE/DATABASE 同步接口权限、轻协作/保管不变量和历史字段边界；维护顶部行号目录。GEO 仅作为历史能力、地址规则保持。

## C2 独立 Review 补充回归

- 对历史 HOME 诉求不再阻碍分配的回归，补充反向用例：同一真实库测试夹具中，既存 `HOME_DELIVERY_REQUESTED` 仍为 OPEN 时可见于待分配；增加真实类型 `INTERCEPT_REFUND` 的 OPEN 异常后，列表不再包含该票，列表总数及概览待分配数各减一；仅测试夹具模拟解决拦截后，原票和原统计恢复。生产过滤/状态逻辑未改。
- 重新编译全部 61 测试源，原定向非 Docker Java 测试 10/10 通过，Maven 退出 0。新增 MySQL 断言编译通过但未实际执行，待批次真实库验收。
