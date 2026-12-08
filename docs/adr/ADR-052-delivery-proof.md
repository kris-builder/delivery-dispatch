# ADR-052：妥投凭证（proof_url）契约与上传通道边界

状态：已接受（2026-12-08，审查轮 R7 整改）

## 背景

V28 迁移为 `delivery_result` 增加 `proof_url` 列，但此前只有演示 seed 写入，作业接口不收凭证——列存在而链路不存在，属于「 schema 先行、契约未闭环」。

## 决策

1. **接收**：`POST /api/v1/staff/parcels/{id}/delivery-results` 接受可选 body `{"proofUrl": "<object-key>"}`；批量签收路径本期不收凭证（批量场景无逐票拍照动作）。
2. **校验**：对象键字符集 `[A-Za-z0-9._/-]`、长度 ≤255、拒绝空白与控制字符；非法键 `400 INVALID_REQUEST`。不接受完整 URL：展示侧域名/签名由对象存储网关决定，作业端只产出键。
3. **落库**：仅 `DELIVERED_TO_RECIPIENT` 结果行写入 `proof_url`；幂等指纹 `Fingerprint(parcelId, reasonCode, proofUrl)` 纳入凭证键，同键不同凭证视为不同请求。
4. **展示**：前端 `deliveryProofLink` 二次 sanitise（拒控制字符/反斜杠、拒 `//` 协议相对、仅允许 http(s) 或单斜杠相对路径），渲染为链接而非内嵌图片，避免凭证域 SSRF/钓鱼面。
5. **上传通道（保留项）**：生产应走预签名 PUT（对象存储直传 + 回调校验 content-type/大小），本演示不接真实存储；键由演示 seed 与测试写入。该边界在 README「已知边界」明示。

## 后果

- 验收：`PickupCodeGuardTests.deliveryProofKeyPersistsAndInvalidKeyRejected` 断言落库值与非法键拒绝；
- 代价：幂等键语义变化（旧客户端不带 body 时指纹含 `proofUrl=null`，与历史操作键兼容，因历史指纹序列化不含该字段——重放旧键会命中旧指纹记录，行为不变）；
- 不做：凭证审核流、OCR、保留期策略（演示边界）。