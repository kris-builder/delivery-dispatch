# 0001 扫码入站、自动分区与查件

Status: delivered（原核心扫码/分区/自动分配、清单外隔离与作废已合入 `main`；ADR-051 精确地址收口已进入集成分支，现行契约以下文为准，真实库回归待补；批次核对/迟到/改片区等未实现增量见 `tickets/backlog/fulfillment-0001/`）

## 范围与现行流程

1. **应到预报**：网点导入上游批次与逐票应到明细（演示调度另支持 `POST /api/v1/staff/inbound-batches/live` 现场新预报），运单号按 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。导入只建立预报，扫码后才形成有效实收。
2. **扫码与跨批自动定位**：操作员通过 `POST /api/v1/staff/inbound-batches/{batchId}/receipts` 连续扫码（支持 `brandCode` 来源身份、`quarantineIfUnlisted`；旧 `brandPayload` 仅供已提交请求的旧指纹核对）。扫到另一批次应到件返回 `409 INBOUND_BATCH_MISMATCH`，前端调 `GET /api/v1/staff/inbound-batches/locate?waybillNo=` 由后端一次定位应到批次后以原 `Idempotency-Key` 重试。
3. **自动分区与补分**：`InboundAreaMatcher` 仅按「街道 + 小区/楼栋」（`area_rule`）精确匹配有效片区；只忽略空白，不删除期、栋，不按品牌/三段码或唯一街道推断；未知/冲突不得自动选片区；未命中返回 `MISSING_ADDRESS`、`NO_EFFECTIVE_RULE` 或 `MATCH_UNCONFIRMED`，保留实收进待补分队列，由操作员调 `POST /api/v1/staff/parcels/{parcelId}/area-assignments` 补分。
4. **重复扫码与计件**：`inbound_receipt` 用生成列 `active_parcel_id` 唯一约束未作废实收；重复扫码返回 `200 ALREADY_RECEIVED` 且不重复计件。有效实收命中片区计给扫码人，待补分件首次补分计给补分人；调度作废错录实收（`POST /api/v1/staff/inbound-receipts/{receiptId}/voids`）同步扣回 `inbound_receipt` 的计件事实（V50 起与实收同表、同事务）。
5. **入站自动分配（V39–V42）**：实收、隔离放行或补分确定有效片区后，若为已确认上门件且无开放拦截/隔离，直接按当天片区生效负责人（**在岗替班人 → 在岗固定负责人 → 待分配**）写入 `parcel.assigned_employee_id` 与 `assigned_event_id`。原草案、`auto_operation_id`、`ON_DUTY` 班次及片区 `carrier_mode` 包干自动建批机制已移除/未启用；配送员须本人扫码领取后才转移实物保管。

## 清单外隔离与复核

- **清单外扫码**：本网点应到清单均未列入时，普通扫码返回 `409 WAYBILL_NOT_EXPECTED`；操作员确认实物在场后以新 `Idempotency-Key` 提交 `quarantineIfUnlisted: true`，写入 `issue_case`（`INBOUND`、`UNLISTED`、`UPSTREAM_REVIEW`），不计实收与计件。
- **调度复核**（`POST /api/v1/staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews`）：

| 裁决 | 行为 |
| --- | --- |
| `RELEASE` | 缺单号或清单外暂存核实放行（须 `identityConfirmed: true` 与 `targetBatchId`，缺单号补 `waybillNo`）；破损件拒绝放行（`409 INBOUND_REVIEW_BLOCKED`）。 |
| `RETURN` | 交回上游后置 `RETURNED` / `RETURNED_UPSTREAM`，解除网点保管。 |
| `WRITEOFF` | 仅限破损隔离件报损结案，置 `DAMAGED_CLOSED`，保留初次实收与报告人。 |

## 现行接口

| 接口 | 说明 |
| --- | --- |
| `POST/GET /api/v1/staff/inbound-batches`、`POST /api/v1/staff/inbound-batches/live`、`GET /api/v1/staff/inbound-batches/{batchId}`、`GET /api/v1/staff/inbound-batches/locate`、`GET /api/v1/staff/inbound-batches/{batchId}/home-staging` | 批次导入/列表/现场新预报/详情/单查定位/上门候选。 |
| `POST /api/v1/staff/inbound-batches/{batchId}/receipts`、`GET /api/v1/staff/inbound-receipts/{receiptId}`、`POST /api/v1/staff/inbound-receipts/{receiptId}/voids` | 连续扫码、实收详情与调度作废扣回计件。 |
| `POST /api/v1/staff/inbound-batches/{batchId}/quarantines`、`POST /api/v1/staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews` | 隔离登记与复核。 |
| `GET /api/v1/staff/parcels/pending-area`、`POST /api/v1/staff/parcels/{parcelId}/area-assignments`、`GET /api/v1/staff/me/sort-credits` | 待补分列表、人工补分与本人有效/作废计件明细。 |
| `GET/POST/PATCH /api/v1/staff/area-rules*` | 街道+小区/楼栋精确规则（冲突返回 `409 AREA_RULE_CONFLICT`）。 |

## 权限与未实现边界

- 入站实收、补分与隔离登记限本网点操作员；隔离复核、入站作废与规则维护限本网点调度；外网点与驿站员工越权均拒绝。
- **未实现（延后至 `tickets/backlog/fulfillment-0001/`）**：批次核对完成（`reconciled_at` 写入口）与迟到实收标记、调度更正已分区包裹片区、破损当面验收照片流与外部承运商生产对接。
