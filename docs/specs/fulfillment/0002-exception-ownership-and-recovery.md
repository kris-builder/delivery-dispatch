# 0002 异常跟进与返站核实

Status: delivered（配送受阻、问题回库、网点问题件两岗处理、入站隔离、转运差异与电商拦截已合入 `main`；遗失超时任务、赔付申请表与找回入库未实现）

## 现行已落地能力

- **异常统一持久化**：`fulfillment` 通过 `parcel_exception` 与只追加 `exception_action` 记录异常类型、发现环节、保管/责任/处理单位、状态与动作历史。
- **配送受阻与问题回库（V40–V42）**：
  - 配送员登记受阻原因（6 码：`RECIPIENT_UNREACHABLE`、`ACCESS_BLOCKED`、`RECIPIENT_REFUSED`、`WRONG_PHONE`、`WRONG_ADDRESS`、`RECIPIENT_REQUESTED_STATION`）后，包裹仍为 `OUT_FOR_DELIVERY` 且**由本人手持**，可恢复联系后直接签收（仅一笔派费）。
  - 配送员办理**问题回库**时本人扫码一次交回（免网点二次确认），登记开放 `DELIVERY_PROBLEM` 异常，包裹转回在站待处理；**网点调度或操作员**通过 `GET /api/v1/staff/delivery-problems` 与 `POST /api/v1/staff/delivery-problems/{exceptionId}/resolve` 核实处理后方可重新领件。
- **入站隔离与转运差异**：入站破损/缺单号/清单外进 `inbound_quarantine`（见 [0001](0001-inbound-scan-and-area-matching.md)）；驿站分拨发现破损/错件/缺件记 `transfer_check`，拒收实物由**网点操作员本人扫码一次收回**，`MISSING` 绝不伪造回交（见 [驿站交接](../pickup-station/0001-transfer-and-receiving.md)）。
- **外部电商拦截**：HMAC-SHA256 签名回调 `POST /api/v1/integrations/ecommerce/intercepts` 写入 `INTERCEPT_REFUND` / `REROUTE_REQUEST` 待办，阻止新领件与分拨授权（见 [0003](0003-fsm-brand-adapter-and-intercept-webhook.md)）。

## 权限与并发边界

- 配送员仅查/操作本人手持件与本人待办；网点操作员与调度仅处理本网点问题件与差异；驿站站长仅查看/登记本站交接差异；历史改上门诉求仍可追溯，无新增诉求入口。
- 所有状态更新遵循 `STATE.md` 固定锁序（`READ_COMMITTED` + `operation_receipt` 幂等占位）。

## 未实现范围（延后二期）

- 以下能力在早期设计中曾规划，**现行数据库与代码均未实现**（不存在 `compensation_claim` / `evidence_file` 表）：后台缺失超时转「遗失待核」定时任务、赔付申请入口与审批流程、遗失后找回入库扫码入口、自动赔付金额计算与打款。
