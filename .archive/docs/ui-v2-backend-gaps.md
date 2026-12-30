# UI v2 对齐原型后的后端接口缺口清单

> **状态更新（V28 已全量补齐）**：以下 1–7 项后端缺口已通过 Flyway `V28__industry_alignment_recipient_pickup_code_and_preferences.sql`、Java 后端契约与 `web/` 前端真实接线全部落地并通过全量回归（后端 202 项 + 前端 49 项）。

对照菜鸟 / 顺丰 / 快递100 / AfterShip / ShipStation 五个真实产品做细节对齐后，前端与 V28 后端已全量对接。以下是历史缺口基线与解决说明：

## 1. staff 侧没有运单列表 / 搜索 / 分页接口（阻塞全量运单检索）
- 证据：`delivery/src/main/java/org/example/delivery/fulfillment/InboundController.java:117-121`
  `GET /staff/parcels` 的 `waybillNo` 为必填精确匹配参数，无 status / area / q / page 参数。
- 现状后果：运单工作台只能取最新入站批次的 expected 清单再限并发逐票查询（抽样视角），
  无法做跨批次全量检索、服务端过滤与分页；搜索框目前只能在前端已加载子集内过滤。
- 建议契约：`GET /staff/parcels?status=&area=&q=&page=&pageSize=`，返回与现 Result 同构的列表 + total。

## 2. 运单主体缺收件人 / 地址 / 电话字段（customer 列做不真）
- 证据：`fulfillment/WaybillLookup.java:78-79` Result 仅 parcelId/waybillNo/status/firstReceivedAt/
  receivedBatch/area/pendingAreaReason/expectedBatches/events，无收件人姓名、掩码手机号、收货地址。
- 现状后果：工作台「收件地址」列借用批次 detail.expected 的 street/community（真实数据但只到小区+街道）；
  收件人姓名在概览待返站候选里仍靠 `DEMO_WAYBILL_MAP` 演示映射补（App.vue），收件人端详情地址 likewise。
  ShipStation 式 customer 列（姓名+联系方式）无法真实化。
- 建议契约：Result 与 recipient Detail 增加 `recipientName`、`maskedPhone`、`address`（staff 侧按角色脱敏）。

## 3. 履约事件缺操作人与签收凭证（顺丰式"谁派的/谁签的+凭证图"做不了）
- 证据：`fulfillment/WaybillLookup.java:77` Event 仅 (type, occurredAt)；
  `tracking/RecipientParcels.java:179` Event 有 stationName/stationAddress 但无 courierName/courierPhone；
  `eta/RouteEstimates.java:125` ActualDelivery 仅 deliveredAt/kind/destination，无 proofUrl/signatureUrl。
- 现状后果：时间线只能展示"发生了什么+时间"，无法展示操作主体与签收照片/签名；
  收件人查件的"现在谁在保管"由 businessContact 提供当前保管方（AI 客服已移除）。
- 建议契约：Event 增加 `actorName`/`actorRole`（脱敏电话可选）；ActualDelivery 增加 `proofUrl`。

## 4. 全仓库没有取件码（菜鸟一键取件 / 取件码卡片做不了）
- 证据：`pickupCode|pickup_code|取件码` 在 delivery/src/main/java 全库 0 命中；
  `pickupstation/StationPickupController.java` 仅 shelvings / pickup-confirmations / home-delivery-requests（员工侧作业）。
- 现状后果：收件人端「驿站已备好待取」只能以"运单号 + 收件手机号人工核验"作为兜底凭证
  （RecipientPage.vue pickup-credential 区块已如实注明），没有可出示/可扫码的取件码。
- 建议契约：shelvings 成功后签发 `pickupCode`（随 STATION_PICKUP_READY 事件下发），
  新增收件人侧 `GET /me/parcels/{id}/pickup-code` 与驿站侧核销校验接口。

## 5. 收件偏好写入面过窄（配送时间窗等写不进去）
- **更新（体验精简）**：经业务审视，配送时间窗、放门口、联系偏好三项仅回显给收件人、无任何作业侧消费，属死数据，已整体移除（V37）。收件偏好仅保留有真实业务的「必须送货上门」（`homeOnly`，拦截驿站分拨）。本节「扩展结构化偏好」建议作废，不再扩展业务范围。
- 历史基线：`tracking/RecipientTrackingController.java` `PUT /api/v1/recipient/preferences` 请求体仅 `{parcelId, homeOnly}`；曾设想的 `timeWindow`/`leaveAtDoor`/`contactPreference` 落库路径已随 V37 删除。

## 6. staff ETA 只有单票接口（已对接，但列表化缺批量契约）
- **更新（体验精简）**：ETA 已整体移除（V36，ADR-048），本节仅存历史基线；工作台「预计送达」列同步删除，签收后展示实际交付。
- 证据：`eta/RouteEstimateController.java:56-60` `GET /parcels/{parcelId}/route-estimate` 单票。
- 现状：本轮工作台已为派送中运单限并发对接该接口（预计送达列 + 详情行），功能不缺；
  但若要把 ETA 铺到全部状态桶或下推到列表接口，需要批量估时契约以避免 N+1。
- 建议契约：`POST /staff/route-estimates:batch` 或列表接口内嵌 estimate 摘要。

## 7. 演示会话 TTL 偏短 + 员工/收件人单会话互斥（投屏演示摩擦）
- 证据：实跑两次会话过期跳登录（间隔约 10-15 分钟）；员工登录页存在
  「当前使用收件人会话」互斥提示（App.vue），切视角必须先在另一端退出。
- 定性：identity-demo profile 的配置与既有安全设计，不是业务接口缺口；
  但投屏演示建议 demo profile 延长 TTL 或允许员工/收件人双会话并存（仅 demo）。

## 前端本轮已自洽补齐（不依赖上述缺口）
- 待取件独立状态桶（修正 STATION_PICKUP_READY 误归已签收，与收件端口径对齐）+ 概览待取件指标卡直达。
- 工作台搜索框（运单号/地址子串）、更新时间列排序（aria-sort）、收件地址列（批次 expected 真实数据）、
  预计送达列（曾对接 staff route-estimate，已随 V36 移除）、计数 footer、sticky 表头、选中行高亮、Esc 关闭、开详情焦点落关闭按钮。
- 宽屏详情改不遮罩右侧栏（ShipStation 式，aria-modal=false），窄屏保留底部 sheet（aria-modal=true）。
- 收件人详情首屏横向四步进度（上门/驿站两套文案，派送异常红步），列表卡补驿站名行（菜鸟式）。