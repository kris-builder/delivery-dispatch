# 网点直派领域模型收敛（33 → 23 张）

状态：**已实施并合入 PR #62（main `cceeddc`，V54，23 张活动表）；最终隔离验收及远程 CI #134 已通过（后端 285/285、前端 66/66、Linux Compose smoke）。完整真实浏览器闭环待验；未经确认不得迁移既有数据库。**
日期：2026-12-31。历史起点为 PR #61（`3ee6c07`，V42）及 33 张候选提交 `62e366aa`；当前主线为 PR #62（`cceeddc`，V54）。本文其余设计内容保留原方案和历史映射，现行模型以 DATABASE/Spec 为准。

## 一、业务边界与取舍

唯一主要客户：末端多品牌共配网点老板或调度。支持应到预报（当前仍是模拟导入，不宣称真实品牌接入）→ 实际扫码收件 → 精确地址匹配/补分 → 在岗负责人/临时替班 → 配送员本人领件 → 上门/代收签收或受阻、本人普通/问题回库 → 真实异常处置 → 派费与核对。驿站只做本站分拨实收、差异和实物交回、确认可取、取件码/人工核销，不建独立经营、货架、消费者自助等模块。保留真实证据、身份权限、操作重放、并发与消息可靠性；不引入新角色、计划/班次/趟次、虚拟通知或全公司财务。

约束决策：
- 一个在运营的驿站只有一个实际自取点（现 TransferRoster 已有防二次建点），未登记地点的驿站不可接收；有历史例外先审计，不能猜测。
- 一个员工对应至多一个账号；不要求所有历史员工能登录，不把就业状态和登录状态混合。
- 片区固定负责人只是一项当前配置，临时替班和请假是独立事实；不改旧指派/已领取件。
- 当前投递任务与运单合并，变更历史作为版本化快照事件，绝不冒称收件人已同意。
- 原登记、实际保管、责任人、处理结果是不同事实；不能为了减表合并成一个状态。
- 23 = 20 个业务/履约表（含凭证、对账）+ 3 个可靠性表（operation_receipt、outbox_event、mq_consume_dedup）。不计 Flyway 管理表、临时迁移映射及经批准保留的历史归档。

## 二、33 → 23 映射总表

| # | 目标表 | 来源（确保所有 33 张活动表有归宿） |
|---:|---|---|
| 1 | org_unit | org_unit + pickup_point |
| 2 | employee | employee_account + worker_profile |
| 3 | delivery_area | delivery_area + area_duty |
| 4 | area_rule | area_rule |
| 5 | courier_leave | courier_leave |
| 6 | area_substitute | area_substitute |
| 7 | inbound_batch | inbound_batch |
| 8 | inbound_expected | inbound_expected |
| 9 | inbound_receipt | inbound_receipt + sort_credit |
| 10 | parcel | parcel + delivery_agreement（当前任务投影） |
| 11 | parcel_event | parcel_event（含旧任务版本快照历史） |
| 12 | custody_handover | custody_handover |
| 13 | operation_receipt | operation_receipt |
| 14 | delivery_action | delivery_attempt + delivery_result |
| 15 | delivery_proof | delivery_proof |
| 16 | transfer_batch | transfer_batch |
| 17 | transfer_item | transfer_item + parcel_authorization |
| 18 | issue_case | inbound_quarantine + parcel_exception + transfer_check |
| 19 | issue_action | inbound_quarantine_review + exception_action |
| 20 | outbox_event | outbox_event |
| 21 | mq_consume_dedup | mq_consume_dedup |
| 22 | settlement_ledger | settlement_ledger |
| 23 | settlement_reconcile_diff | settlement_reconcile_diff |

注意：旧投递约定的全部版本进入事件快照并被新投递动作引用；旧上门授权历史如存在，在迁移设计中保存完整源记录及真实引用，不作为当前分派权限。上述目标不是把历史事实删除。

## 三、共用数据库规则

- MySQL 8.4，InnoDB，ID BIGINT、业务时间 DATETIME(6)（北京时间）、业务日 DATE，金额 DECIMAL(12,2)，运单号 VARCHAR(64) utf8mb4_0900_bin，保持前导零、大小写；街/小区精确匹配同理。密码哈希与私有凭证不可导出明文。
- PK、UQ、IDX、FK、CHECK 分别表示主键、唯一约束、查询索引、外键及同表内状态约束。所有关键引用以 network_id 复核；优先复合 FK(network_id,id)，组织/员工角色、在职登录、范围、状态跨表判断在同一事务加锁验证，不能谎称 MySQL CHECK 可查另一张表。
- 当前状态投影独立于追加事实。对实体引用原则上 RESTRICT，不级联删除历史。旧列数据为 NULL 不自动推断事实；旧数据存在异常，迁移中止并报告冲突。
- 命名统一：employee_id 是新人员主体，station_id 是 org_unit 中实际驿站；旧 account_id、worker_id、point_id 是不同命名空间。历史回执 JSON 和事件详情保留原字节语义；提供旧 ID 映射/明确版本适配，不能从数字相等猜身份。

## 四、字段与约束（目标逻辑规格，非已执行 DDL）

### 1. org_unit — 网点与驿站
id PK；kind NETWORK/PICKUP_STATION、parent_id?、code、name、timezone、business_phone?、active；station_area_id?、station_address?、station_contact_phone?、station_pickup_active；legacy_point_id? UQ（历史别名，不是第二个地点实体）。
UQ(code),(parent_id,id)，IDX(parent_id,kind,active,id)；parent→org_unit，(parent_id,station_area_id)→delivery_area。NETWORK 必须无 parent 和地点字段；驿站 parent 为本网点，when pickup_active 地点地址/片区必须完整，地点启停独立于组织启停。
迁移保留 org_unit.id；按 pickup_point.site_unit_id 合到唯一驿站，旧点/名称/地址快照留存。孤点、多点、非协作驿站点、跨网点、无法证明真实站点禁止自动归并。

### 2. employee — 员工与账号
id PK；network_id、unit_id、role_code、employee_no?、display_name?、employment_active；login_name?、password_hash?、login_status ACTIVE/DISABLED/NO_LOGIN、must_change_password、session_version；legacy_account_id? UQ、legacy_worker_id? UQ。
FK network/unit→org_unit；UQ(network_id,id),(unit_id,employee_no),login_name；IDX(network_id,role_code,employment_active,id),(unit_id,login_status)。登录名和哈希同步存在；NO_LOGIN 无登录凭据；在职但停用账号不可新领件，原手持权仍真实存在。历史非现行岗位仅供追溯，禁止新登录/派工。
迁移匹配原注册绑定一对一，保留独立旧命名空间。已有账号无档案者不虚构工号/姓名；未绑定档案为 NO_LOGIN；旧操作者/handler/计件多为账号 ID、责任人/手持人/费用受益人多为 worker ID，必须逐 FK 映射；不以数字相等合并。会话可按已确认的切换策略统一失效要求重新登录；旧哈希不重算。

### 3. delivery_area — 片区（含当前固定负责人）
id PK；network_id、code、name、active、fulfillment_mode DIRECT/PICKUP_STATION、contracted_station_id?、fixed_employee_id?、fixed_owner_updated_at?（现版本比较令牌，原样保留）。
UQ(network_id,code),(network_id,id)，IDX(network_id,active,id)；站点、员工复合 FK；mode、目标站及固定负责人/比较时间成组约束、有效同网点配送员校验。同版本并发修改仅一个成功；代班先于负责人；只影响新自动分配。迁移原 area_id、area_duty worker 映射和更新时间，不虚构更新人。

### 4. area_rule — 片区地址规则
id PK；network_id、street、community、area_id、active、updated_by_employee_id。UQ(network_id,street,community)，IDX(network_id,area_id,active)，复合 FK 关联同网点片区及操作者；非空 canonical 地址，保留栋/期/楼号，未知/冲突进入人工补分，不推测三段码。停用保留历史，归一冲突停迁。

### 5. courier_leave — 实际请假
id PK；network_id、employee_id、start_date、end_date、reason?、status ACTIVE/CANCELLED、created_by?、created_at、version。FK employee、actor same net，IDX(employee_id,status,start_date,end_date),(network_id,start_date,end_date,status)。CHECK start<=end、合法状态及版本；任何 ACTIVE 区间覆盖当日则不可新领，不影响旧手持。旧日期/取消事实、creator 缺失原样保留。

### 6. area_substitute — 当日替班
id PK；network_id、area_id、service_date、employee_id、created_by?、created_at。UQ(area_id,service_date)，IDX(network_id,service_date)，同网点 area/employee/actor FK。锁片区后查有效在岗员工；当日临时负责人优先，不生成旧班次或重写历史指派。

### 7. inbound_batch — 应到批次
id PK；network_id、source_system、source_batch_no(binary)、source_fingerprint BINARY(32)、imported_by_employee_id、imported_at；UQ(network_id,source_system,source_batch_no),(network_id,id)；IDX(network_id,imported_at,id)。同批同载荷重放，异载荷拒绝；历史指纹原样，不重新算 hash。真实外部接口不在本轮范围。

### 8. inbound_expected — 每批预报的独立快照
PK(batch_id,parcel_id)，network_id、recipient_name?/phone?、street?/community?/address?、imported_at；UQ(network_id,batch_id,parcel_id)，IDX(network_id,parcel_id,batch_id)；同网点批次和 parcel FK。应到不是实收；多批中的地址保留独立快照；正常实收使用被扫描批次的信息，不能以 parcel 最新地址回写原预报。

### 9. inbound_receipt — 实收及分拣计件
id PK；network_id、batch_id、parcel_id、scan_event_id、received_by_employee_id、received_at、matched_area_id?、void_event_id?/voided_at?；credited_employee_id?、credit_event_id?、credited_at?、credit_void_event_id?；active_parcel_id 生成列（未作废为 parcel_id）。
UQ(active_parcel_id),UQ(scan_event_id),UQ(network_id,id)，IDX(network_id,batch_id,voided_at,id),(network_id,credited_employee_id,credited_at,id)。复合 FK 到预报、同票事件及真实 actor/area。作废事件/时间成组；计件人/事件/时间成组；已计件实收作废时计件同步反冲，credit_void_event_id 引用实际作废，未计件不制造扣回。
收到人与计件受益人可不同！后补分、隔离放行仍按现规则归属原实际人员/首次有效补分人员，不重复计件；作废后允许真实新实收。迁移保留 receipt.id、scan/void，按唯一 sort_credit(receipt_id) 左连接，不凭最新状态补历史。

### 10. parcel — 运单当前状态、责任人与当前派送任务
id PK；network_id、waybill_no(binary)、brand_code、recipient_name?/phone?、street?/community?/address?（实际批次快照）、address_area_id?/name?、pending_area_reason?、preference_home_only；task_method HOME/PICKUP?、task_home_address?、task_station_id?、task_target_area_id?、task_source?、task_confirmed_employee_id?/time?、task_consent_reference?（有证据才填）、task_revision?、active_task_event_id?；stage、holder_kind、holder_unit_id?/holder_employee_id?/holder_station_id?、assigned_employee_id?、assigned_event_id?、pickup_event_id?、version、created_at/updated_at。
UQ(network_id,waybill_no),(network_id,id)，IDX(network_id,assigned_employee_id,stage,id),(network_id,holder_employee_id,stage,id),(network_id,holder_station_id,stage,id),(network_id,stage,updated_at,id),(network_id,address_area_id,stage,id)。任务空或完整；HOME详细地址无站点、PICKUP真实站点无 HOME task 地址。当前实际保管为 NETWORK/WORKER/STATION/RECIPIENT（独占真实对应实体），IN_TRANSFER仍本网点，配送在途是本人手持，站内是实际接收方，妥投后移给收件人；实际历史异常先核对。指派负责人、当前实物保管方、任务目的地绝对分开。
旧 agreement 所有有效与失效版本保留原 ID/版本/来源/地址/确认与废止信息，写入带可追溯原来源的历史任务快照；当前活动快照指针映射，旧无任务不得伪造。实收首次有详细地址生成 NETWORK_DEFAULT，不表示收件人同意；无地址或冲突待核对、不可绕过补分/改派、已领/在途历史不覆盖。

### 11. parcel_event — 不可变业务事件及任务版次快照
id PK（已有真实 ID 不变）；network_id、parcel_id、event_type、actor_employee_id?/actor_unit_id?（WEBHOOK/system 无员工时保留来源）、operation_receipt_id?、occurred_at、trace_id、details JSON；typed 指针 cause_event_id?/task_event_id?/pickup_event_id?/transfer_item_id?/source_receipt_id?；任务事件快照 task_revision,method,station_id,target_area,address,source,confirmed_by/at,consent_reference,superseded_at（均按事件类型）。legacy_source?/legacy_pk? UQ，migration_recorded_at? 区分迁移时间和原事实时间。
UQ(parcel_id,id),(parcel_id,task_revision) 条件只给任务快照；IDX(parcel_id,occurred_at,id),trace_id,operation_receipt_id,pickup_event_id。业务事件只追加，旧事件 ID、时间和 JSON 不篡改；旧 agreement/退役授权可迁的历史快照明确为 MIGRATED 记录，不伪造真实操作、员工、签收或同意，不重新触发 MQ/派费。业务关键索引、指针、状态不藏进自由 JSON。引用事件必须同票。

### 12. custody_handover — 保管权物理交接
event_id PK/FK；parcel_id；from_kind/[unit_id,employee_id,station_id]、to 同组、condition_code。每个物理转移事件至多一条、每端按 kind 独占主体；from 与当前保管事实一致，实际扫码本人和交接双方是不同概念。允许语义明确的 NETWORK→NETWORK 实发/回交事件；不能在缺件时造实物转移；IDX(parcel_id,event_id)。旧 event_id 和方向、原真实主体映射，禁止把“分配”当“领走”。

### 13. operation_receipt — 命令幂等
id PK；actor_type EMPLOYEE/WEBHOOK、actor_id（分命名空间；员工身份映射）、network_id、command、operation_key(binary)、request_hash BINARY(32)、result JSON?、committed_at?、client_occurred_at?，建议 request_schema_version/response_schema_version（旧为 1）。
UQ(actor_type,actor_id,command,operation_key) 的旧业务域保持，先鉴权再锁回执/原结果重放；不同载荷409，未完成预占和业务写同事务，失败全回滚。旧 key/hash/JSON 原样保全，旧三段码字段、货架、离线编码仍可核验，旧 actor/point/issue ID 的重放兼容用明确映射或版本接口，不重算 hash，不让旧 key 再执行。一个操作可含多条事件。

### 14. delivery_action — 统一投递尝试与结果的类型化记录
id PK；parcel_id、event_id、row_kind ATTEMPT/RESULT、action_kind（原失败/签收/驿站READY/核销类型）、task_event_id?（对应当时版次而非当前）、pickup_event_id?、station_receipt_event_id?；attempt_key?/no?/counts_as_attempt?/reason_code?、occurred_at；sign_type?、actual_station_id?、station_name_snapshot?、destination_snapshot?、pickup_reference?（历史）、pickup_code? VARCHAR(16)、code_expires_at?、verification_method?、proof_id?/legacy_proof_ref?、related_attempt_action_id?/supersedes_action_id?、legacy_source?/legacy_id?。
UQ(event_id,row_kind) 防旧两类同事件重合丢失；UQ(parcel_id,attempt_key)，UQ(legacy_source,legacy_id)，IDX(parcel_id,task_event_id,counts_as_attempt),(parcel_id,row_kind,occurred_at,id),(actual_station_id,action_kind,pickup_code)。关联/替代必须同票无循环；ATTEMPT有时点/编号/key/计次规则、失败原因和相应任务；新签收或实际交付须对应当前领件或驿站实收以及实际交接；READY只准备可取，不转移保管、不算妥投。新取件码六位保留前导零，TTL按现行72h，旧记录不截断。一个来源事件可能有旧 attempt 和 result 两行，不强合一条；related_attempt/supersedes 保全。

### 15. delivery_proof — 签收凭证文件元数据
id PK；network_id、parcel_id、object_key、content_type、size_bytes、sha256_hex、uploaded_by_employee_id、uploaded_at、expires_at、revoked_at?/purged_at?。
UQ(parcel_id,object_key)，IDX(network_id,purged_at,expires_at/revoked_at)；正大小、合法时序，业务结果仅关联同票真实存在且可用凭证；私有文件权限、内容哈希、撤销与清理周期独立。迁移原对象键、大小、哈希及时间，不生成假凭证；旧 proof_url 无法对应对象键时保留历史引用不可冒充可下载附件。

### 16. transfer_batch — 交接单
id PK；network_id、target_station_id、batch_no、status、published_by_employee_id、published_at、version；UQ(network_id,batch_no),(network_id,id)，IDX(network_id,target_station_id,status,id)；FK 有效本站隶属网点，保留真实批号和发布身份。状态沿用 PUBLISHED/RECEIVED/CLOSED；整批仅代表交接计划，逐票已实发且实际接收/差异/回交证据才推进批次，关闭缺件批次不等于缺件已找到。禁止直接把批次状态当一批实物均签收。

### 17. transfer_item — 交接明细即本站授权
id PK；network_id、batch_id、parcel_id、target_station_id（受 batch 约束）；authorization_event_id?、authorization_status ACTIVE/USED/REVOKED/RELEASED（不可证历史 LEGACY_UNMAPPED 禁止新写） 、authorization_version、valid_until?/earliest_pickup_date?（过渡保留实际语义）、sent_event_id?/received_event_id?/returned_event_id?、release_event_id?；ready_action_id?/pickup_action_id?、ready_code?/code_expires_at?、active_code 和 active_parcel_id 生成列（后者仅 ACTIVE/USED 时取 parcel_id）；旧 source auth 关联、旧 point/name/address 快照或 legacy id 仅过渡。
UQ(batch_id,parcel_id),(batch_id,id),UQ(active_parcel_id)，活跃取件码仅 USED、已收且 READY 未核销/回交时在同网络+驿站唯一；CHECK 新记录已实发才能 received/returned，received 与拒收 returned 互斥，READY 需 received，pickup 需 READY，REVOKED 无 sent，USED 须 sent；索引(target_station_id,状态,id),(parcel_id,状态,id)；同票和同站 event FK，状态用实际授权/发送/接收/回交/撤销/核销事实控制。授权存在≠物理发出，实发≠站点实收，实收≠收件人妥投。码必须绑定本次收到事实；已过期未领仍不复用同站当前码，核销后解除占用。不把旧拒收仍 USED 的状态默认为可重新分派；在明确实物回到网点且旧授权撤销/释放方可另建交接。原授权的历史状态/version、旧明细ID、时间和事件完整映射；异常/观测错件由 issue_case 处理，不制造假 transfer_item。

### 18. issue_case — 统一异常工单（原始报告 + 当前处理投影）
id PK；network_id、category、kind、status、version；reported_parcel_id?、temp_no?、observed_waybill_no?、inbound_batch_id?/initial_receipt_id?、transfer_batch_id?/transfer_item_id?、discovered_phase/unit_id、reporter_employee_id?、discovered_at、report_operation_id?、report_note?/evidence_ref?；linked_parcel_id?（核实后关联）、last_handover_event_id?、responsible_unit_id?/employee_id?、handling_unit_id、handler_employee_id?、due_at?；legacy_quarantine_id?/legacy_exception_id?/legacy_transfer_check_id? 各 UQ。
分类 INBOUND(MISSING_LABEL/UNLISTED/DAMAGED)、TRANSFER(WRONG/DAMAGED/MISSING)、DELIVERY(DELIVERY_PROBLEM)、RETENTION、INTERCEPT；旧退役类型可历史只读，不新增入口。UQ(network_id,temp_no)、条件 UQ(active_quarantine_parcel_id)（只限未决入站隔离），条件 UQ(quarantine_report_op)；交接批量差异按原操作+条目去重，item 可空；不将普通问题一票多条强制合一。IDX(network_id,handling_unit_id,status,due_at,id),(network_id,linked_parcel_id,category,kind,status),(network_id,inbound_batch_id,id),(network_id,transfer_batch_id,transfer_item_id,id)。按类别 CHECK 必要来源、工单/条目网络；无标签原 parcel/运单可空、缺件不创造实物交接、错件保留真实观察单号；旧 webhook/滞留没有员工或 operation 时保留 NULL。
迁移 quarantine 各行独立；exception 各行独立；仅按 transfer_check.exception_id 确认真实一对一并合并报告数据，旧两ID保留，不猜测重复；原 reported 与核实后 linked 不覆盖。原活动状态与终态动作不一致时停止并审查。

### 19. issue_action — 追加处置/复核事实
id PK；network_id、issue_id、action_type、actor_employee_id?、acted_at、event_id?、operation_receipt_id?、result_status?、reason/evidence、details JSON；入站终态复核专用 decision? RELEASE/RETURN/WRITEOFF、verified_at?、resolved_parcel_id?/waybill_no?/receipt_id?/target_batch_id?；legacy_review_quarantine_id?/legacy_exception_action_id? 各 UQ。
FK 同网点 case/actor/parcel/batch/receipt、同票事件/回执；IDX(issue_id,acted_at,id),(network_id,resolved_parcel_id,acted_at,id),(operation_receipt_id)。每隔离工单至多一最终复核、原复核 op 唯一（生成条件列）；放行必须真实核实 parcel/waybill/receipt/目标批次，退回/报损保持原可空数据；普通动作可多条、一个批操作多动作。动作追加、工单当前状态、实际保管如发生变化必须同事务，旧不存在的 actor/evidence 不补造。站长报告差异，操作员扫码真实收回；配送员当前手持必须本人回交或继续签收，网点有实物后才能处理。

### 20. outbox_event — 同事务可靠发件箱（保留）
id PK；network_id、parcel_id?、waybill_no(binary)、event_type、topic、sharding_key(binary)、delay_seconds、deliver_after、payload_json、status PENDING/SENT/FAILED、retry_count、last_error?、trace_id?、created_at/sent_at?。
IDX(status,deliver_after,id),(waybill_no,id),(trace_id)；履约事实与 outbox 同事务，relay 以现行顺序发同网点即时事件、延迟独立。保持原 outbox ID、payload、发送状态和重试时间，不因迁移重放已完成业务。无模拟通知；实际延时预警与签收费仍依赖可靠消费。

### 21. mq_consume_dedup — 消费端去重/重试/DLQ（保留）
id PK；biz_key UQ（现 outbox:<id>，旧值不改）、consumer_group、topic、waybill_no(binary)、consume_status PROCESSING/DONE/DLQ、attempt_count、last_error?、payload_json、created_at/updated_at/completed_at?。IDX(consume_status,updated_at,id),(waybill_no,id)。历史回放通过 biz_key 关联 outbox 检查网点，不强加旧数据无依据的 FK。
占位 INSERT ... ON DUPLICATE KEY UPDATE id=id → 行锁→ NESTED savepoint 投影；真实恢复失败、次数/DLQ、受权限控制重放均保留。账务独立外层结算锁与事务；失败可重试且不会重复派费。

### 22. settlement_ledger — 不可变派费流水（保留）
id PK；network_id、parcel_id、waybill_no(binary)、beneficiary_employee_id（旧字段 account_id 实际 worker ID，按映射）、biz_type、amount DECIMAL(12,2)、currency CNY、business_date、ref_ledger_id?、source_event_id?、operator_employee_id?（旧登录身份）、remark?、created_at。
保留原业务唯一性（旧 UQ waybill_no,biz_type,account_id 语义以新受益人映射）；强制本次实际妥投费用不重复，由外层锁和事务内 parcel 检查 DELIVERY_FEE/RECONCILE_COMPENSATION；是否增设每票费种唯一生成约束，须先审计旧流水/红冲规则不误伤。IDX(network_id,beneficiary_employee_id,business_date,id),(network_id,business_date,biz_type,id)。派费、漏账补差、历史扣减与红冲原值不变，新增只按有效妥投，严禁 UPDATE/DELETE，旧扣减保留只用既有红冲链。站点实收/确认可取不可发派费。

### 23. settlement_reconcile_diff — T+1 漏账对账差异（保留）
id PK；network_id、parcel_id、waybill_no、beneficiary_employee_id、business_date、diff_type MISSING_DELIVERY_FEE/历史 AMOUNT_MISMATCH、expected_amount/actual_amount DECIMAL(12,2)、status OPEN/COMPENSATED/IGNORED、compensated_ledger_id?、detected_at/resolved_at?。
UQ(network_id,business_date,waybill_no,diff_type)，IDX(network_id,business_date,status,id)。同 parcel 锁内重查是否已支付，幂等登记漏账、可重复发现但只补一次；真实签收费先到账时按实际旧规则关闭差异，不伪造对账。AMOUNT_MISMATCH 只保留历史语义，不扩大本轮功能。

## 五、状态与并发不变量

| 场景 | 唯一真相/事务要求 |
|---|---|
| 导入 | 批次号+指纹唯一；预报≠实收，不产生持有/计件/派费 |
| 实收 | 操作回执→parcel 行锁→当前交接许可/活动实收→片区/任务事实→实收事件与一笔计件，同事务关联 |
| 自动分人/更换固定负责人/替班 | 片区/员工范围和在岗验证；固定负责人版本冲突仅一人成；不重写历史指派和在途件 |
| 补分/改派 | 只未领件；地址冲突须核对上游/正确批次；已手持必须原本人真实交回后才可重新派 |
| 领件 | 核对本人、当前指派、有无隔离/拦截/出勤；写唯一此次 pickup_event_id 与 custody_handover，重复同键重放 |
| 受阻/回库/签收 | 只有当前手持者和此次 pickup_event_id 能写；受阻不改保管；普通回库清空领取标识可再领；问题回库登记开放问题；签收与回库竞争仅一结果 |
| 驿站 | 实发与实收分开、缺件不造到站、错破实际回交；READY 非妥投、核销才真实交付 |
| 异常 | case 投影及 action/实际 parcel 状态同事务，归口与手持者分开；角色/同网点限制 |
| 消息和账 | 履约+outbox 原子；relay/dedup/DLQ/重放保留；结算外层分布式锁+内部 parcel FOR UPDATE，按实际妥投事实只入一笔 |

继续遵守现有一致的全局锁顺序：幂等回执→parcel（多票按 ID 稳定排序）→当前交接条目/授权状态→实收及片区/任务/目标站共享锁→异常工单→员工→交接批。固定负责人管理原先片区→员工，不反锁 parcel；站点码生成的 station X 锁必须早于该站任何共享锁，未知面单待核得真实 parcel 后先锁 parcel 再锁工单并重新校验。MQ 消费入口 outbox/去重→parcel；结算分布式锁在事务外、不在持员工/异常锁时反锁包裹。具体 SQL 以每个切片的锁图和死锁/竞争测试验证。

## 六、实现顺序与迁移

**仅在已批准的隔离分支实施。** 实际主线 V42，33 表分支含未执行 V43–V45。V1–V42 不修改或重写。若历史数据会触发 V43/V44 的非空保护，不能指望后续 V46 挽救前置阻断，也不得为通过迁移而清空历史：先经审批明确无损保留/归档路径，方案在尚未发布的迁移草稿阶段可审查。V45 非空 mock 通知完整归档不计现行模型。
建议分批，并保留独立提交、迁移及验收记录：

1. **S0 基线与迁移合约**：冻结 V42 与候选分支，完整清点迁移/数据/规范/HTTP/前端引用，设计新旧 ID 交叉映射，停写/停 relay 与对账；先在隔离合成库/授权备份副本制作预检和恢复演练；真实数据库另获明确迁移授权。
2. **S1 组织身份与片区（−3）**：一站一点、统一员工主键、片区负责人；全库分阶段更新所有 FK 和 API 别名，包括费用受益人和操作者。先建替代新结构、映射/校验，再切换写入/读取，不并行改同一共享主体。
3. **S2 入站计件（−1）**：收件/计件受益人合表，保留有效实收唯一、作废和旧历史；普通导入→实收→补分/派发验证，保留普通导入 D 修复。
4. **S3 任务与投递动作（−2）**：当前 task 进 parcel、历史协议进类型化事件，尝试与结果合动作、保管与凭证仍独立；有效领取指针、旧操作重放、签收/回库竞态。
5. **S4 驿站交接许可（−1）**：transfer_item 成唯一授权；逐票实发/实收/缺错件/拒收回库/核销验证，必须上门约束，站点码唯一。在收敛授权时与 S5 共享关联字段先一并定义，不重复改写交接。
6. **S5 异常统一（−3）**：5→2，原报告/身份/观察单号与验证/终态分离，特殊隔离唯一/复核幂等。保留 E 修复的真实调度待办，并兼容旧回执、历史与跨网点。
7. **S6 消息、账务与最终清退（0）**：更新实际外键、读模型、索引和 API 适配；校验原消息 ID/状态、费用受益人、历史差异/红冲及金额，保留所有现行功能；最终提交留存关系/备份证据后才退出旧结构、核对活动 23 表。不要提前 DROP。

每批先编写可验证目标 DDL/数据映射和回退程序，验收后再进入下一批。设计期用独立工作树，只有不共享写范围时才并行；依赖的迁移顺序严格控制。MySQL DDL 会自动提交，不能声称整套迁移是单事务可回滚。保留旧表或可验证完整备份直到切换成功；切换后已有新写入时不得直接恢复旧快照覆盖，需要停写、前向修复或受验证的回退迁移。

## 七、验收门槛（必须全部通过）

- 数据迁移：MySQL 8.4 空库生成目标 23 个活动表，另列 Flyway/归档；V42→目标历史升级和原 V20/24/25/38/42 专项回归；非空退役数据保护、失败恢复和临时映射清理；每张旧表行级映射完整，孤儿 FK/重复有效实收/重复归属/旧ID歧义为0；只追加历史事件、保管双方、身份/业务日/金额/哈希/证据文件保持一致。
- 业务：普通非 demo API 导入实际批次→扫码、未知地址→补分、自动分人/请假/替班、重复入站/作废重收→仓库与人员计件，扫码领件→妥投或受阻/普通回库/问题回库→工单核实；地址冲突不绕过；交接批缺失/错破件、站点真实接收和取件码核销（收件人最终取得才妥投）。
- 并发/安全：同一票多人领件、领取/签收/回库竞争、迟到旧领取请求、负责人同版本、相同键相同载荷与不同载荷、旧命令回执及外部 ID 映射；未授权/跨网点/跨驿站/跨人访问拒绝。
- 消息与账：同事务 Outbox；停 relay、消费故障/3次 DLQ、重复/迟到消息、恢复/重放、真实滞留工单；每笔实际妥投仅一派费，T+1漏账补记、旧红冲/负值与分组金额保真。
- 工程：真实 DB 回归（CoreConcurrencyHttpTests、AreaFixedOwnerHttpTests、CourierLoadReturnHttpTests、DeliveryProofHttpTests、ParcelTraceHttpTests、TransferReceivingHttpTests、StationPickupClosureHttpTests、S6OutboxTests、Settlement*Tests、历史迁移测试），全 Java、Vue/typecheck/build、Compose smoke；实际浏览器多角色主链、交接、回库、离线恢复。当前前端普通预报/作废入口仍不完整，不能用 demo/SQL 夹具宣称完整老板浏览器闭环，需单列是否补最小既有后端入口供真实验收。不得在用户 Windows 启动 Docker；远程隔离 CI 另经批准。
- 最终报告真实完整 CI 及实际 E2E 证据，审查每个切片和最终目标表清单，与用户确认方可合入 main。生产数据、用户真实数据库从未在本设计轮访问/迁移。

## 八、设计阶段冻结与未决验收

23 张不是强制的 vanity metric。保留三张工程可靠性表及独立货权事实、凭证与账务。若迁移证明某一合并无法无损保留历史、业务约束变弱或索引性能恶化，则停在该切片，优先保障实际业务，报告是否需要调整表数。不得为达数字牺牲权限、幂等、历史证据或重复记账约束。S1–S5 已实施并合入主线，前述迁移、HTTP 和全量 CI 证据已通过；完整真实浏览器闭环及非空用户实际库升级仍需单独验收，不据此声称生产部署。
