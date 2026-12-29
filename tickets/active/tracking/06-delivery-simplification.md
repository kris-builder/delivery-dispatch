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

## B1 片区与出勤（进行中）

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

- B2 分配与调度：parcel 现任负责人回填、入库按片区生效人自动分配（待补分/待分配分开计数、缺人不致入库失败、重复扫码不重分配/不覆盖人工改派）、待分配首派、改派（服务端核验本网点/实持/目标在岗/可派/版本/无阻断，与领件竞争一方成功）、停用草案发布与上门授权运行时。
- B3 去趟次：本次领件事件 + 实际保管替代 delivery_trip/trip_parcel；delivery_attempt.trip_parcel_id 先转可空、按 received_event_id/closed_event_id 保全历史尝试/手持/交接/签收/派费，校验无孤儿再删 FK/表；单票/批量/离线切换。
- B4 受阻及回库：本人扫码一次回库（操作员不复扫）、普通/问题两去向、滞留作普通回库统计原因、两岗处理问题件（同时只生效一次）、删 earliest_pickup_date 日期锁与 DEFER_NEXT_DAY 新写入（历史可读）。
- B5 页面收敛：调度/操作员/配送员/驿站/收件人按角色精简。
- B6 清理验收：删 duty_shift/shift_member/delivery_plan*/delivery_trip/trip_parcel 等运行时已清退的表；T01–T14 验收（含 T14 真实 MySQL 升级覆盖旧司机在途/已分配/已实领/旧留仓/旧待返站/已收回/问题件/历史尝试/凭证/派费）。

## Tests / Test Results

- V39 增量：Flyway 40 迁移到 v39 成功。
- B1 出勤核心（独立验证）：CourierAttendanceTests 8/8 + V38ToV39UpgradeTests 2/2，BUILD SUCCESS（Docker 29.8.2）。
- 后端 test-compile BUILD SUCCESS；前端 npm ci + npm run build（vue-tsc+vite）✓ built。
- 注：B1–B3 联合集成期间，依赖旧精确班次的领取/草案测试暂红，待 B2/B3 去趟次/停草案后整体转绿（用户已接受联合集成验证）。

## Unverified Items

- B1 运行时改造、B2–B6 全部未实现/未验证。
- 破坏性迁移（删表/收缩 delivery_attempt.trip_parcel_id）尚未执行；遇无法无损迁移历史数据先找用户。

## Blockers

- 无（B1–B3 整体推进中）。