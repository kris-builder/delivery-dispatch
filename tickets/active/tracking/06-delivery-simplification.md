# 配送精简（B0–B6）｜delivery-dispatch-simplification-final

- Status: in-progress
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

待做（B2/B3 收尾，核心闭环后继续）：
- HomePickupReassignments 改派改 assigned_worker_id；WaybillLookup ON_LEAVE→courier_leave；ConsistencyAudit/RecipientBusinessContacts/DemoShowcaseData 去 trip/班次残留；planning 草案运行时停用。
- 前端 CourierWorkbenchPanel.vue 趟次→当前手持、回库入口适配新契约。
- 旧领取/草案/授权/趟次测试按新契约重写（当前走 HTTP 编译绿但运行时红，属退役语义）；V38→V40 存量升级测试。
- B4 受阻/问题件两岗处理、B5 页面收敛、B6 删表+T01～T14。

## Tests / Test Results

- V39 增量：Flyway 40 迁移到 v39 成功。
- B1 出勤核心（独立验证）：CourierAttendanceTests 8/8 + V38ToV39UpgradeTests 2/2，BUILD SUCCESS（Docker 29.8.2）。
- B2/B3 核心闭环：CourierCoreLoopTests 2/2，BUILD SUCCESS（真实 MySQL/Testcontainers，mysql:8.4.13）；V40 Flyway 迁移成功（修正重复索引 ix_parcel_holder_worker 后）。
- 后端主代码 compile + test-compile BUILD SUCCESS；git diff --check 通过（仅 CRLF 警告）。
- 注：依赖旧精确班次/草案/趟次的领取/授权旧测试走 HTTP 编译绿但运行时红（退役语义），待按新契约重写后整体转绿（用户已接受联合集成验证）。

## Unverified Items

- B2/B3 收尾（改派/WaybillLookup/审计/联系/造数/草案停用/前端工作台/旧测试重写/V38→V40 升级测试）未实现/未验证。
- B4–B6 全部未实现/未验证；破坏性删表尚未执行；遇无法无损迁移历史数据先找用户。
- 全量 verify（含旧测试转绿）与前端 build 尚未在 B2/B3 收尾后复跑。

## Blockers

- 无（B1–B3 整体推进中）。