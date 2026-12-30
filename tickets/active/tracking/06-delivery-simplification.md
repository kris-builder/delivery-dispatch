# 配送精简（B0–B6）｜delivery-dispatch-simplification-final

- Status: dev-complete
- Source Branch: refactor/delivery-simplification
- 基线: main@99b3fcd（V38，PR #56 司机移除已合入）
- 权威需求: `delivery-dispatch-simplification-final.md`（215 行）
- 硬约束: 不增技术栈/不扩业务/不把已删流程换名重实现；破坏性迁移先迁引用再删表、按事实回填、矛盾行单列；无法无损迁移先找用户。

## B0 基线与依赖核实（完成）

- 集成基线 main@99b3fcd / V38，CI 全量 verify 绿（250 测试）。司机在途升级缺口已补（V38 + V37ToV38UpgradeTests）。
- 待清退依赖扫描：`delivery_plan|plan_item|plan_adjustment|plan_release|duty_shift|shift_member|delivery_trip|trip_parcel|earliest_pickup_date|DEFER_NEXT_DAY` 主代码 139 处 / 20 文件。
- 在岗判定核心模式 `EXISTS shift_member ON_DUTY 当天 AND NOT EXISTS ON_LEAVE 当天` 分布：StationQueries.ON_DUTY_FILTER、CourierPickups 候选(47–64)、HomePickupAuthorizations(85–92)、WaybillLookup(191/252)、CourierTripLifecycle.onDutyToday。
- **关键架构事实**：B1–B3 代码紧耦合，无法各自独立绿。去掉「必须有班次」会破坏依赖 shiftId 的趟次开启（CourierPickups.openOrLockTrip）。故「在岗模型(B1)+分配(B2)+去趟次(B3)」须作为整体后端改动一起落地、一起验证，提交按逻辑切片。

## B1 片区与出勤（完成）

设计（V39）：
- 默认在岗：active NETWORK_COURIER 当天即在岗，不再要求班次。
- courier_leave：人 + 日期段（start_date/end_date），status ACTIVE/CANCELLED，可取消；请假当天不参与新件自动分配。
- area_substitute：网点 + 片区 + 业务日唯一代班人（uq area_id+service_date），只影响生效后新分配件。
- 生效负责人：片区业务日 → 当天替班人(在岗)优先 → area_duty 固定负责人(在岗) → 待分配。
- 历史转换：旧 ON_LEAVE 班次成员按业务日转单日请假（同人同日去重）。duty_shift/shift_member 暂保留，B6 删表。

已做：V39__courier_leave_and_area_substitute.sql（增量，历史请假转换保全 shift_member.updated_by→created_by、同人同日去重）。
已做（出勤核心，独立验证通过）：
- CourierAttendance 服务：registerLeave/cancelLeave（乐观版本）、setSubstitute/clearSubstitute（片区业务日唯一）、effectiveWorkerId（替班→固定→待分配）、isOnDuty（本网点有效配送员+账号 ACTIVE+当日未请假）。
- StationQueries.ON_DUTY_FILTER 改默认在岗+账号 ACTIVE+courier_leave；onDutyWorkersForShift 保留签名兼容草案链（B2 删）；新增 leavesCovering/substitutesAt 查询。
- StationScheduling.setDutyStatus 委托到 courier_leave 单一真相源（不双写 shift_member.duty_status），旧入口请假一致性已处理。
- 新端点：GET/POST /staff/courier-leaves、POST /staff/courier-leaves/{id}/cancel、GET/POST/DELETE /staff/area-substitutes。
- 前端 StationSchedulingPanel.vue 重做为「默认在岗+请假/取消+片区替班」；api.ts 增 deleteJson。
- 删旧 StationSchedulingTests（退役精确班次语义），新增 CourierAttendanceTests（8 用例）+ V38ToV39UpgradeTests（升级/空库 2 路径）。
待做（B2/B3 联合）：入库自动分配挂 effectiveWorkerId；去趟次后移除草案/上门授权运行时与 shift 残留校验。

## B2–B6（待做，整体后端与 B1 一起验证）

### B2+B3 联合改造清单（已摸清耦合与复用点）

复用（不重写）：OperationReceipts 幂等、queries.lockParcelForUpdate 并发锁、events.writeEvent + custody_handover 交接事实、ParcelStateMachine、DeliveryOutcomes 签收、凭证链、OutboxEventService 消息、settlement_ledger 结算。

数据（V40 起，先迁引用再删表）：
- parcel 增 assigned_worker_id（现任负责人，可空=待分配）+ assigned_event_id（本次指派事实，复用事件 ID，不造改名趟次表）。
- 入库 createReceipt（InboundReceipts:246）：areaId 非空且 RECEIVE 时，改 authorizeRegularCourier → 按 CourierAttendance.effectiveWorkerId(areaId, 业务日) 写 assigned_worker_id；无片区→待补分(pending_area_reason)，有片区无人→待分配(assigned null)，分开计数；缺人不致入库失败；重复扫码不重分配/不覆盖人工改派。
- delivery_attempt.trip_parcel_id 转可空、按 event_id 保全历史尝试；校验无孤儿后 B6 删 fk_delivery_attempt_trip_parcel + trip_parcel/delivery_trip。
- 删 earliest_pickup_date 新写入与 DEFER_NEXT_DAY（历史可读，B4）。

代码：
- CourierPickups.pickup：去授权/趟次/班次/日期锁；改查 parcel.assigned_worker_id==本人 + CourierAttendance.isOnDuty + holder NETWORK/IN_STATION/无隔离/无拦截；重复扫已持件→recordDuplicatePickup；更新 holder→WORKER + COURIER_PICKED_UP 事件 + custody_handover（复用）。
- CourierPickupQueries：currentTrip→当前手持（parcel.holder_worker_id + stage，无趟次）；pickupItems 候选按 assigned_worker_id；去 shift_code/trip 列。
- CourierTripLifecycle：loadReturn→本人扫码一次回库（无 tripId，按 parcel+事件键，B4）；closeIfSettled/openOrLockTrip 移除。
- HomePickupAuthorizations/DraftPlans/DraftReleases/DraftGenerator/DraftPlanStore/PlanRevocations：停用运行时（B6 删表 delivery_plan*/plan_release*）。
- HomePickupReassignments：改派改 assigned_worker_id（服务端核验本网点/实持/目标在岗/可派/版本/无阻断，与领件竞争一方成功）。
- WaybillLookup(191/252)：ON_LEAVE 校验改 courier_leave。
- 前端 CourierWorkbenchPanel.vue：趟次→当前手持；StationSchedulingPanel 已 B1 改。
- 测试：领取/草案/授权旧测试按新契约重写；主链（入库→分配→领取→签收）及时验证，不等 B6。

验证策略：B1 出勤已独立绿；B2/B3 每个可验证切片（自动分配、本人领件、回库、签收主链）及时定向跑；整体集成后全量 verify。

## B2+B3 履约核心（核心闭环已验证，阶段性审查点）

已做（主代码编译绿 + 核心闭环真实 MySQL 验证通过）：
- V40 增 parcel.assigned_worker_id/assigned_event_id/pickup_event_id + fk_parcel_assigned_worker + ix_parcel_assigned；手持索引复用 V15 ix_parcel_holder_worker（不重建）。历史回填：ACTIVE HOME_PICKUP 授权负责人、WORKER 手持人、未关闭 trip_parcel.received_event_id→pickup_event_id；delivery_attempt.trip_parcel_id 转可空。
- HomeAssignments（新）：入库按 effectiveWorkerId(替班→固定→待分配) 写 assigned_worker_id，仅尚无负责人时分配（重复扫码/人工改派不覆盖）；缺人保持待分配不阻断入库。InboundReceipts.authorizeRegularCourier 与 AreaAssignments 人工补分均挂此分配。
- CourierPickups.pickup 重写：只认 assigned_worker_id==本人 + isOnDuty + holder NETWORK/IN_STATION/无隔离/无拦截；去授权/班次/趟次/日期锁；重复扫已持件 recordDuplicatePickup；写 COURIER_PICKED_UP + custody_handover + pickup_event_id（复用幂等/锁/事件/交接）。
- CourierPickupQueries：currentTrip→currentWork（当前手持 holder_worker_id+pickup_event_id+stage；今日已处理按事件）；pickupItems 按 assigned_worker_id；ELIGIBLE_PICKUP_BASE（无 worker 过滤）供 InboundBatches.detail 复用，ELIGIBLE_PICKUPS=BASE+本人过滤。
- CourierLoadReturns（新，替代 CourierTripLifecycle）：本人扫码一次回库，无 tripId，按运单+pickup_event_id 键；RETURN_LOAD→IN_STATION 直接可复领；保留 assigned_worker_id；显式 receivedEventId 须等于当前 pickup_event_id（旧请求保护）；restorable=本人+在岗+无拦截；重复回库查最新 COURIER_LOAD_RETURNED 事件。
- CourierDelivery：LockedParcel 加 pickupEventId，去 trip/trip_parcel 锁与 closeIfSettled；delivery_attempt.trip_parcel_id 插 NULL；终态清 pickup_event_id；Result 去 tripId。DeliveryOutcomes.AUTHORIZED 改 pickup_event_id IS NOT NULL。
- CourierController：/staff/me/current-work、pickup 去 expectedAuthorizationVersion、/staff/me/load-returns（无 tripId）；CourierBatchScans PICKUP 去授权版本参数。

核心闭环证据（CourierCoreLoopTests，真实 MySQL/Testcontainers，2/2 BUILD SUCCESS）：
- 入库自动分配→本人待领清单→本人领取（holder WORKER、pickup_event_id 记录）→当前手持→SELF 签收（DELIVERED、pickup_event_id 清空）。
- 本人领取→一次回库（IN_STATION、restorable=true、assigned 保留、pickup_event_id 清空）→当天本人直接再领（OUT_FOR_DELIVERY，无需操作员返站）。

## B2/B3 收尾 + B4 后端 + 测试重写（完成，定向验证通过）

收尾代码（主代码 compile 绿）：
- HomePickupReassignments：改派改 parcel.assigned_worker_id（parcelId+expectedParcelVersion，单 targetWorkerId+reason）；已实领/pickup_event_id/OUT_FOR_DELIVERY/WORKER 拒绝 PARCEL_ALREADY_PICKED_UP；目标须 isOnDuty；STATION_TRANSFER 互斥；与本人领取并发一方成功。端点 POST /staff/parcels/reassignments（InboundController）。
- WaybillLookup：去 pa join 改 p.assigned_worker_id；Assignee=(workerId,workerName,onLeave)；onLeaveUncollected 用 courier_leave。
- ConsistencyAuditService：趟次不变量改 pickup_event_id；授权审计仅 STATION_TRANSFER。RecipientBusinessContacts：去 trip EXISTS 改 pickup_event_id IS NOT NULL。DemoShowcaseData：删 prepareShift/午夜 scheduler。
- git rm planning/*（DraftGenerator/DraftPlanController/DraftPlanStore/DraftPlans/DraftReleases/PlanRevocations）+ HomePickupAuthorizations。InboundReceipts 去 homePickups 依赖；HomeStagingCandidates 去授权 NOT EXISTS（候选=已确认 HOME 在库件，不再按授权排除）。

B4 后端（受阻仍手持/回库分流/两岗问题处理）：
- ParcelStateMachine.FAIL_DELIVERY：OUT_FOR_DELIVERY→OUT_FOR_DELIVERY 自环（受阻仍手持，可续派）。FulfillmentEventConsumer PARCEL_DELIVERY_FAILED 期望 stage OUT_FOR_DELIVERY。
- DeliveryProblems（新，复用 parcel_exception/exception_action，kind=DELIVERY_PROBLEM）：open/hasOpen/resolve（调度+操作员两岗只生效一次）/list。CourierDelivery.fail 登记问题、deliver 自动关闭问题；删 receive/scanReturn/Action.RETURNED（操作员上门复扫移除，驿站退回仍走 pickupstation.TransferReturns）。
- CourierController：删 station-returns 两端点；加 GET /staff/delivery-problems + POST /staff/delivery-problems/{id}/resolve。
- CourierLoadReturns：NORMAL{LOAD_RETURN,UNDELIVERED_TODAY,RECIPIENT_RESCHEDULE}/PROBLEM{6 失败原因}；问题回库 open 问题且 restorable=false；普通回库遇未解问题 409 PARCEL_HAS_OPEN_PROBLEM。CourierPickups：ELIGIBLE_PICKUP_BASE 排除未解 DELIVERY_PROBLEM；pickup 内联 open-problem 守卫。

测试重写（退役旧草案/班次/趟次/授权语义，按新契约重建）：
- 退役删除：planning/*4、DraftAdjustmentHttpTests、DraftPlanHttpTests、CourierTripClosureHttpTests、StationSchedulingHttpTests、StationAuthorizationTests。confirmHome 夹具移入 InboundBatchTests；webhook 夹具提取 WebhookFixtures。
- 重写：CourierPickupHttpTests（幂等重放/异键 ALREADY_PICKED_UP/非本人 403/并发单事件/拦截阻断，4 用例）、CourierLoadReturnHttpTests（普通回库当天再领+重放/问题回库两岗放行/旧领件事件保护，3 用例）、HomePickupReassignmentHttpTests（未领改派/已领拒绝/与领取并发，3 用例）。
- 适配：CourierCoreLoopTests 补 T07 受阻仍手持续派（3 用例）；ParcelTraceHttpTests 测试1 改新模型领取→受阻→拦截追溯+隐私；Wave1CrossTrackIntegrationTests 改收件人实时见签收/受阻/回库；InboundReceiptTests 两处旧草案/授权断言改新模型。
- 各测试类用唯一 spring.application.name 隔离 Testcontainers 库（activate 非幂等）。

定向证据（真实 MySQL/Testcontainers mysql:8.4.13，BUILD SUCCESS）：
- CourierAttendanceTests 8/8、CourierCoreLoopTests 3/3、CourierPickupHttpTests 4/4、CourierLoadReturnHttpTests 3/3、HomePickupReassignmentHttpTests 3/3、ParcelTraceHttpTests 3/3、Wave1CrossTrackIntegrationTests 1/1、InboundReceiptTests 24/24。

待做：B5 配送员手机端工作台整体重写（2165 行，去趟次/授权/留仓明日再派，对齐 current-work/pickups/load-returns/delivery-problems）+其组件测试；调度首页重组、操作员问题处理页、StationScheduling 退役；B6 删表（V41）+V38→V41 升级测试+T01～T14；全量 verify+前端 build+E2E 重写；文档/STATE 同步；统一交付审查。

## 全量测试迁移 + B5 调度侧（提交 8095cc6 / 168d16b / 5e4b200）

- 旧 schema 集成测试迁移至默认在岗/直记负责人/去趟次：CoreConcurrency、IndustryAlignment、DeliveryProof、FaultRecovery、Observability、PickupCodeTtlAndProof 夹具去班次去趟次，改 assigned_worker_id+pickup_event_id+custody_handover；ParcelStateMachine FAIL_DELIVERY 改 OUT_FOR_DELIVERY 自环；CourierMigration 限定 V19 历史 scope；退役 showcase 班次测试。
- pendingReturn 指标改计开放配送问题（parcel_exception kind=DELIVERY_PROBLEM status=OPEN），新「待网点处理」语义；精简后配送员回库 RETURN_LOAD→IN_STATION，不再产生 PENDING_STATION_RETURN（该 stage 仅留操作员返站流）。
- StationQueryTests 迁移默认在岗+请假：补配送员 ACTIVE 账号种子，请假改 courier_leave，全天在岗无班次小时边界，fixture 含孙兰共 3 人；ShowcaseAccess 改派资格查 parcel.assigned_worker_id。
- B5 调度侧：退役 PlanningDraftPage/planning-draft 入口与导航（vite 移除 planning 入口）；ParcelAssignee 改 {workerId,workerName,onLeave}，改派项去 expectedAuthorizationVersion、结果去 earliestPickupDate；人员名册改 /staff/workers；canReassign 按在站+网点持有判定。
- 证据：8 类定向全绿 + StationQuery/ShowcaseAccess 13/13 + Observability 1/1；前端 vue-tsc + vite build 通过（105 modules）。全量后端复跑确认中（full-test3.log）。

## B5 配送员工作台重写 + 调度导航收敛（提交 c7a262f / 17ec7b0）

- CourierWorkbenchPanel.vue 整体重写至无趟次模型：数据源 /staff/me/current-work（work.items 手持 + processedItems 今日已处理）；KPI 待领/手持(含受阻)/受阻/今日签收；分组 PENDING 待配送(attemptCount0)/BLOCKED 受阻(attemptCount>0 仍手持)/PROCESSED。
- 删趟次/授权/留仓明日再派全套（defer/pendingDefer/batchDefer/班次 tag/validUntil/tripParcelId）；单票「交回网点」走普通回库 LOAD_RETURN，复用扫码队列幂等键+查证+重试基础设施；扫码领件 /staff/me/pickups（去 expectedAuthorizationVersion）、扫码交回 /staff/me/load-returns{waybillNo,reasonCode,receivedEventId}。
- 保留：批量签收/失败、OfflineSyncPanel、拦截红屏、语音播报、凭证上传、签收时效预警、离线队列。
- courierWorkbenchHelpers.ts 重写：CurrentWorkDetail/HeldParcelItem/PickupResult/LoadReturnResult；buildWorkGroups/filterVisibleWorkGroups/isBlocked；formatLoadReturnOutcome 按 restorable 区分「当天可再领/待网点处理」，重复回执中性、问题件待网点处理。
- 调度导航删配送草案入口；「员工班次与片区」改「片区负责人与请假」；退役 PlanningDraftPage/planning-draft 入口与 planningDraftPage.test.mjs。
- 测试：courierWorkbench.test.mjs 重写 9 用例（分组/连扫前导零/刷新挂起/回库复扫/超时查证/签收移组/受阻仍手持/单票交回/资格分离/卸载停队列/批量可见选中）；batch2 三测试改 current-work/workGroups；batch3 导航、batch6 helpers 对齐。前端 60 测试全绿，vue-tsc+vite build 通过（105 modules）。

## B6 清理与删表（V41，完成）

- V41__drop_retired_plan_shift_trip_tables.sql：先删保留表外键（parcel_authorization.fk_authorization_shift/fk_authorization_release、delivery_attempt.fk_delivery_attempt_trip_parcel），再按子→父删 plan_release_item/plan_adjustment/plan_item/plan_release/delivery_plan/shift_member/trip_parcel/delivery_trip/duty_shift。parcel_authorization 仅留驿站职责（STATION_TRANSFER）；delivery_attempt.trip_parcel_id 与 parcel_authorization.shift_id/release_id 保留为可空历史引用（新写入一律 NULL）。
- 运行时清退：删 StationScheduling.java；StationSchedulingController 删 /shifts GET/POST 与 duty-status 端点（保留 courier-leaves/area-substitutes/shift-couriers 名单）；StationQueries 删 onDutyWorkersForShift/shiftMembersAt/shiftsAt/shiftAt/lockPickupShift 及 Shift/PickupShift/ShiftMember 记录与 SHIFT_* 常量；stationTime 删 formatShiftCode；CourierDelivery INSERT 去 trip_parcel_id。
- 上门链退出 parcel_authorization：TransferBatches 装载拦截改 parcel.assigned_worker_id IS NOT NULL（已分配上门）+ STATION_TRANSFER 授权防重复分拨；候选资格改 assigned_worker_id IS NULL + 仅 STATION_TRANSFER 非 REVOKED 排除。
- 测试适配：station-query-seed.sql 拆出班次种子 station-query-shift-seed.sql（仅迁移测试 V2 历史库加载）；StationQueryTests 两个 V4 审计测试改验证 V39 请假转换（保全 updated_by、不臆造操作人）+ V41 删表；QueryCountBenchmarkTests 去班次插入（默认在岗）；TransferReceivingHttpTests.authorizeDirectPickup 改 assigned_worker_id；offlineQueue.e2e.mjs 改 current-work。
- 历史迁移测试作用域不变：CourierMigrationTests（V13.1→19）、V38ToV39UpgradeTests（V38→39）在历史库验证旧表，不受 V41 影响。PerformanceExperimentRunner 为手动性能实验（surefire 默认模式不纳入 CI），仍引用旧表，单列未验证。
- **暂停续接点（2026-12-30 凌晨，用户「暂停明天再继续」）**：B6 代码已全部落盘（未提交，工作树磁盘保留）；前端 60/60＋build 绿；后端全量 verify 跑到 auto-27 被暂停（进程已停、内存释放）。本轮唯一失败 `CourierMigrationTests`（demo 种子删 duty_shift 后该 V13.1 历史测试缺 MORNING 班次）已修——测试内自建 MORNING 班次；AreaRule 8/8、CoreConcurrency 4/4、CourierAttendance 8/8、CourierCoreLoop/LoadReturn/Pickup、InboundReceipt 24/24 等均绿（InboundReceipt 日志 UncategorizedSQLException 为预期负路径）。STATE.md 已同步 V41 基线/锁序/B0–B6 条目。**明日续接**：① 重跑全量 `mvnw verify`（JDK21，`'-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1'`，约 25 分钟）确认全绿；② git add B6 改动（含新文件 V41__*.sql、station-query-shift-seed.sql）＋提交；③ T01–T14 证据计数定稿＋统一交付审查材料；④ PR→CI 三 job 绿→squash 合并→拉 main；⑤ 合入后协调者全量 verify＋归档（scripts/archive-batch.ps1）。E2E（live-batch/refinement-abc/pickup-station/station-return）需对齐新端点实跑（offlineQueue 已改 current-work）。

## B6 收尾修复 + E2E 对齐 + 全量验证（2026-12-30 完成）

续接「暂停明天再继续」后本轮落盘并验证的遗漏修复（均在 B6 授权范围内，不扩业务）：

- **B4 后端真实缺陷**：`CourierLoadReturns.hasDeliveryOrReturnEvent` 原 `LIKE 'DELIVERY_%'` 会把受阻登记 `DELIVERY_FAILED` 当终态阻止回库（违反 15C/T08）。改为仅终态白名单 `DELIVERED_TO_RECIPIENT/STATION_RETURN_RECEIVED/COURIER_LOAD_RETURNED`。补回归 `blockedParcelCanBeProblemReturnedAfterFailedAttempt`（受阻→普通回库 409 PARCEL_HAS_OPEN_PROBLEM→问题回库 200 IN_STATION/NETWORK/restorable=false→未解决再领 409）。CourierLoadReturnHttpTests 3→4。
- **受阻原因带出（§2.2/2.3）**：`HeldParcelItem`＋TS interface 增 `lastProblemReason`；`CourierPickupQueries` 手持子查询取最近 OPEN DELIVERY_PROBLEM 原因。前端 `returnToNetwork`/`queueScan` 对受阻件带出最近未解决原因，显式选其他原因视为纠正；新增 `return-reason-select`（回库原因）下拉。
- **B6 清退遗漏**：删 `StationReturnPanel.vue`＋`courierDeliveryApi.scanStationReturn`（仍调已删除 `/staff/station-returns`）；App.vue 删 pendingReturnCandidates/refreshReturnCandidates/listStaffParcels。
- **B5 页面遗漏**：新建 `DeliveryProblemsPanel.vue`（问题件两岗处理：列表＋筛选＋逐条 resultNote 处理，原键重试/409 EXCEPTION_ALREADY_RESOLVED 刷新/401 会话过期/空结果不提交）。操作员 aux 页签换「补分·问题」，调度 consoleView 增 'problems'（更多业务「问题件」）；DispatchOverviewPanel 历史待返站 nextAction 改「按问题件核实处理」＋open-view problems。
- **收件人/详情口径（§104）**：demoData.classifyFromEventType `DELIVERY_FAILED`→OUT_FOR_DELIVERY「派送异常」（受阻仍手持不显示已返站）、增 `COURIER_LOAD_RETURNED`→IN_STATION「已回库」；RecipientPage stepper/NODE_TITLES 增「配送员已交回网点」；StaffParcelDetail IN_STATION/OUT_FOR_DELIVERY/PENDING_STATION_RETURN 文案改新模型；InboundBatchPanel「在站待安排」改「在站待处理」＋提示去调度计划改问题件/改派。
- **造数脚本**：`seed-showcase-demo.ps1` 重写至新模型（HOME_ASSIGNED 替代 HOME_PICKUP_AUTHORIZED；003/004 受阻 OUT_FOR_DELIVERY；删草案/发布步骤；约定先于实收；Get-ShowcaseState 查 assigned_worker_id＋STATION_TRANSFER）。
- **历史迁移测试修复**：`CourierMigrationTests`（V13.1→19）demo 种子删 duty_shift 后缺 MORNING 班次→测试内自建，正确列 `(unit_id, service_date, code, starts_at, ends_at)`。
- **E2E 对齐新模型（§177/R5）**：`station-return.e2e.mjs` 整体重写——本人扫码问题回库（受阻件自动带出原因）＋响应中断原键重试只一条交接＋新键重复 200 ALREADY_LOAD_RETURNED＋同键改体 409＋跨网点配送员 403 LOAD_RETURN_NOT_AUTHORIZED＋操作员两岗处理＋收件人已回库＋派费 0；快照 SQL 去 trip_parcel/delivery_trip JOIN。`refinement-abc.e2e.mjs` 场景 B 改登记受阻（OUT_FOR_DELIVERY/WORKER）→本人扫码问题回库→新键重复 200→批次徽标在站待处理 1/网点已收回 0→详情在站待领→2 笔派费 3.00；场景 A 凭证链接跟随（本人字节一致/他人 404）与场景 C Outbox 暂停恢复重投已在前轮对齐。`live-batch.e2e.mjs` 已四服务无 AI；`offlineQueue.e2e.mjs` 已改 current-work。

## T01–T14 验收证据映射（真实 MySQL/Testcontainers）

| 验收 | 场景 | 证据测试类 |
| --- | --- | --- |
| T01 | 预报 3 票按 1/2/1/3 扫码补分，实收与有效分拣均 3，无预报不入库 | InboundReceiptTests、InboundBatchTests |
| T02 | 本人领 3 签 2 + 家人代收附凭证，本人读原件他人 404，3 笔派费 4.50 | CourierCoreLoopTests、DeliveryProofHttpTests、SettlementLedgerHttpTests |
| T03 | 请假/替班/存量改派，新件按生效配置分配不回写存量 | CourierAttendanceTests、HomePickupReassignmentHttpTests、HomeAssignments（InboundReceiptTests） |
| T04 | 已领换人：直接改派拒绝→本人交回→改派→接手领取，非本人/跨网点/无效不可领 | HomePickupReassignmentHttpTests、CourierPickupHttpTests |
| T05 | 改派与领件/重复领件/签收与回库/两人处理同一问题并发，注入异常无部分状态 | CoreConcurrencyHttpTests、FaultRecoveryAndConsistencyHttpTests |
| T06 | 上午交回下午再领：一次扫码当天可领，不新增计件，原键重放/旧标识新键不误退 | CourierLoadReturnHttpTests、CourierCoreLoopTests |
| T07 | 受阻仍手持，查件不显示已回库，恢复联系直接签收仅一笔派费 | CourierCoreLoopTests（T07）、ParcelStateMachineTests、ParcelTraceHttpTests |
| T08 | 下班手持 5 票逐票扫码交回，普通 2 问题 3 派费 0，普通可复领问题不可直领 | CourierLoadReturnHttpTests、ObservabilityMetricsHttpTests |
| T09 | 两岗处理：操作员解联系问题、调度核地址改派、拒收核实退回，可追溯未解不可放行 | CourierLoadReturnHttpTests、DeliveryProblems（CourierController resolve） |
| T10 | 回库响应丢失/同键同体重放/同键改体 409/异键复扫/切员工/销毁，只交接一次，跨日仍手持 | CourierPickupHttpTests、CourierLoadReturnHttpTests、offlineQueue.e2e.mjs |
| T11 | UI 筛选不提交隐藏勾选，调度处理缺人负载，操作员无人员管理/改派权限，配送员无他人电话 | batch2/batch3-consolidation.test.mjs、ShowcaseAccessTests、StationQueryTests |
| T12 | 驿站发出/在途/实收/上架/查码/核销/重复拦截/跨站隔离/差异退回，必须上门件拦截分拨，无司机确认 | TransferReceivingHttpTests、PickupCodeTtlAndProofTests、pickup-station.e2e.mjs |
| T13 | 未完成零派费/后续成功一次派费/暂停恢复/重复迟到消息/对账/申诉/冲正，账本只追加原签收人归属 | SettlementLedgerHttpTests、FaultRecoveryAndConsistencyHttpTests、ObservabilityMetricsHttpTests |
| T14 | 空库到最新、V37/司机集成到最新，逐类比对升级前后并继续操作 | V38ToV39UpgradeTests、V37ToV38UpgradeTests、CourierMigrationTests（V13.1→19）、StationQueryTests（V2→V41） |

## Tests / Test Results

- **后端全量 `mvnw verify` BUILD SUCCESS**（JDK21 corretto21.0.13_1，`'-Duser.timezone=Asia/Shanghai' '-Dspring.test.context.cache.maxSize=1'`，真实 MySQL/Testcontainers mysql:8.4.13＋redis:7-alpine，13:22 min）：**Tests run: 176, Failures: 0, Errors: 0, Skipped: 0**。日志 `full-test-b6-final.log`。
  - 关键类：CourierAttendance 8/8、CourierCoreLoop 3/3、CourierLoadReturn 4/4（含新受阻回归）、CourierPickupHttp 4/4、CourierMigration 1/1（V13.1→19，自建 MORNING 班次修复生效）、CoreConcurrency 4/4、FaultRecovery 4/4、InboundReceipt 24/24、InboundBatch 9/9、StationQuery 9/9（V39 请假转换＋V41 删表审计）、TransferReceiving 2/2、V37ToV38Upgrade 2/2、V38ToV39Upgrade 2/2、DeliveryProof 3/3、ParcelTrace 3/3、PickupCodeTtl 2/2、SettlementLedger、Observability、ShowcaseAccess 4/4、QueryCountBenchmark 1/1。
  - Flyway 空库 42 迁移到 v41 成功；V37/V38 存量升级到 v41 逐类比对绿。
- **前端 `node --test tests/*.test.*`：64/64 pass**（含 courierWorkbench 受阻带出原因、deliveryProblems 3 用例、batch3 取件码过期/前导零/同票刷新）。`npm run build`（vue-tsc --noEmit＋vite）绿。
- `node scripts/sync-doc-toc.mjs --check`：All doc TOC line numbers are in sync。
- `git diff --check`／`git diff --cached --check`：通过（仅 LF→CRLF 警告，无空白错误）。
- **CI 第三 job 本地预演 `demo.ps1 -Action Smoke`：exit 0**（隔离项目构建四服务演示栈＋新模型 showcase 种子＋收件人 OTP/登录/查件/本人签收/业务联系方式，冒烟通过后自动清理容器/网络/卷/镜像标签，日志 `logs-smoke-b6.log`）。
- **PR #57 CI 首轮 Backend 抖动修复**：`GovernanceTests.boundedExecutorsApplyTheirOwnRejectionPolicyAndRestoreMdc` 在 CI（Linux 较慢调度）因前序测试异步任务未排空、池非空闲致 `limit=max+capacity` 超计触发 RejectedExecution（本地 Windows 绿）。与 B6 业务无关的测试隔离缺陷。修复：每个池计算上限前先轮询等待 activeCount=0 且队列空（10s 超时）。本地定向连跑 3 次 3/3 绿。
- E2E 浏览器回归（station-return/refinement-abc/pickup-station/live-batch/offlineQueue）：见下「E2E 实跑证据」。

## E2E 实跑证据

- **refinement-abc.e2e.mjs：exit 0，A/B/C 全 PASSED**（独立 -SetupOnly 演示栈 delivery-interview-abc，真实 chromium headless＋MySQL 8.4.13，日志 `logs-e2e-abc-run.log`）。
  - 场景 A：live 3 票本人签 2＋家人代收附合成凭证；本人跟随实际链接获取凭证字节与上传样例完全一致、他人同链接 404；3 有效分拣＋3 笔 DELIVERY_FEE 合计 4.50。
  - 场景 B（新模型）：第 3 票登记受阻 `afterFailStage=OUT_FOR_DELIVERY/WORKER`（仍手持）→本人扫码问题回库 `afterReturnStage=IN_STATION/NETWORK`、restorable=false→新键重复 `200 ALREADY_LOAD_RETURNED (events=1)`（仅一条 COURIER_LOAD_RETURNED 交接）→收件人 `recipientSeesLoadReturned=true`→批次「已签收 2/3、待领件 0、配送中 0、待返站 0、网点已收回 0、在站待处理 1」→详情「在站待领」→派费仍 `2\t2\t3.00`（问题回库不结算）。
  - 场景 C：暂停本实例 Outbox→签收落库 outbox PENDING/派费 0→恢复投递派费 1.50/outbox SENT→同事件重投 consumeResult DONE、dedup DONE\t1、派费仍 1.50（幂等）。
- **station-return.e2e.mjs：exit 0**（独立 showcase 演示栈 delivery-interview-simp，真实 chromium＋MySQL，日志 `logs-e2e-simp-run2.log`，截图 `logs/interview-simp/`）。四角色＋对照网点配送员，390px/1366×768/1440×900：002 本人签收→004/003 受阻件本人扫码问题回库（IN_STATION/NETWORK、restorable=false、原因自动带出）→003 响应中断原键重试只一条 COURIER_LOAD_RETURNED 交接→新键重复 200 ALREADY_LOAD_RETURNED→同键改体 409 IDEMPOTENCY_KEY_REUSED→跨网点配送员 403 LOAD_RETURN_NOT_AUTHORIZED→操作员「补分·问题」两岗处理→收件人已回库＋tel 联系入口→调度详情在站待领＋追溯（配送员已回交网点/本次派送未成功）＋派费 0。快照不变量按包裹状态＋交接事件比对（操作回执条数随重复/越权请求增长属正常，不新增实物交接）。
- **offlineQueue.e2e.mjs：exit 0**（Edge headless，全 mock API，对 simp web）：双标签页离线入队、重载恢复、原 ID 重试、提交快照、失败明细、账号隔离、销毁/切员工停止连续扫码通过。
- **live-batch.e2e.mjs：exit 0**（chromium，simp 栈）：四服务无 AI 断言通过；两批 live 3 票各自 3/3 签收、家人代收可见、3 有效分拣、3 笔派费；重复扫码忽略、手动补分。
- pickup-station.e2e.mjs：脚本已完整对齐 R5（收件人页读六位码→原样填站长核销框提交、不勾人工核验→刷新旧码与复制入口消失→重复核销 404 仅一条交接→独立人工核验用例）。**浏览器实跑受本地原生 ps04 harness 环境阻塞**：test-pickup-station-e2e.ps1 的 docker MySQL 8.4 TCP 就绪检查两次超时（本地 AppServ MySQL 8.0.17 客户端 mysqladmin 与 MySQL 8.4 就绪交互不兼容，readiness 报 `connect to server at '127'`），非代码缺陷。后端取件码/驿站契约已由 PickupCodeTtlAndProofTests 2/2＋TransferReceivingHttpTests 2/2（含上架/查码/核销/重复拦截/跨站隔离/必须上门件拦截分拨）在全量 verify 覆盖。浏览器实跑待 harness mysql 客户端修复后补取。

## Unverified Items

- pickup-station.e2e.mjs 浏览器实跑：本地原生 ps04 harness 的 MySQL TCP 就绪检查环境阻塞（AppServ 8.0.17 客户端 vs docker MySQL 8.4），脚本已对齐 R5、后端契约已测；待 harness mysql 客户端修复后补取浏览器证据。
- PerformanceExperimentRunner 为手动性能实验（surefire 默认模式不纳入 CI），仍引用旧表，单列未验证（合理保留，勿为消搜索结果改历史迁移）。
- 历史迁移测试（CourierMigrationTests V13.1→19、V37/V38 升级）在历史库验证旧表结构，属合理保留。
- `seed-planning-draft-demo.ps1` 名字遗留但实际仅用仍有效的入站/片区端点（无草案/班次/趟次依赖），功能正常，未清退。
- 2C2G 服务器部署为支线，等用户 IP/SSH/架构/Docker 与公网暴露方式确认，不在本批。

## Blockers

- 无。B0–B6 全部完成，后端 176/0/0＋前端 64/64＋build＋TOC＋diff --check 全绿，待 E2E 实跑取证后提交 PR。
## B2 复核待办 · 自动分配与请假并发

- [ ] 用户已确认允许自动分配读完出勤后与请假提交交错。已在途的分配允许按读取时的配置完成，存量由调度改派。请假提交后发起的新分配必须跳过请假人，实际领件仍校验在岗与归属。
- 核查时（0e6f42f 工作树）HomeAssignments.assignOnInbound → CourierAttendance.effectiveWorkerId/isOnDuty 已用普通查询，不为出勤额外加员工行共享锁。HomeStagingCandidates 的 FOR SHARE 保护实收、片区、收件约定，不能因此删除。
- V40 的 fk_parcel_assigned_worker 在写 parcel.assigned_worker_id 时可能对 worker_profile 持有外键检查共享锁，和 registerLeave → lockCourier 的 FOR UPDATE 冲突。保留外键。用两个真实 MySQL 事务交错验证同一员工的自动分配和请假，检查等待情况及请假提交后的下一票。仅在确有等待瓶颈时评估缩短持锁时间，勿把潜在争用当成已证实性能问题。
