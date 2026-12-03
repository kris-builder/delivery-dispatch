# 0003 显式状态机、多品牌适配、外部拦截接入与入站计划收口

Status: ready-for-agent（Stage 4 首个实施模块，前置依赖 Stage 1–3 已随 V19/V18 合入 `main`）

## 问题陈述

当前 `CourierPickups`、`InboundReceipts`、`TransferHandovers` 等服务内的包裹流转判断仍以分散的条件分支为主，缺少显式的有限状态机约束；共配场景下缺少多品牌运单字段（`brand_code`、`grid_code`）与可扩展适配器；网点仅能内部登记异常，尚未打通外部电商“仅退款在途拦截/改址”幂等 Webhook；此外，原工程契约预留的入站实收作废与直派计划撤销入口尚未交付。

## 解决方案

1. **显式有限状态机（FSM）**：在 `fulfillment` 抽出统一、显式的状态转移矩阵（如 `EnumMap` / 状态机组件），集中声明 `parcel.stage`（及关键履约动作）的合法前置状态与目标状态；所有写入口流转前先过状态机校验，非法跃迁（如已签收件回退为派送中、未收回件直接强行再领）统一拒绝并留审计痕迹。
2. **多品牌共配适配（策略 + 工厂）**：`parcel` 增量补充 `brand_code`（默认兼容存量）与 `grid_code`（三段码）；定义 `BrandWaybillAdapter` 接口及按 `brand_code` 路由的工厂，在入站导入与扫码解析多品牌异构报文（不同面单前缀/三段码结构），新增品牌无需修改核心入站或分拣 Service。
3. **外部拦截 Webhook**：新增电商拦截/改址 Webhook 入口，验证共享签名/令牌并经 `operation_receipt` 做幂等占位；在 `READ_COMMITTED` 事务内校验当前状态机位置与实物保管，未终态包裹创建或更新 `parcel_exception` / `exception_action` 并发出跟进待办（同步失效未领出的 `parcel_authorization`），已交付或已退回终态则返回明确业务状态冲突且不产生伪拦截。
4. **入站作废与计划撤销收口**：补齐 `POST /api/v1/staff/inbound-receipts/{receiptId}/voids` 与 `POST /api/v1/staff/delivery-plans/{planId}/revocations`，复用生成列 `active_parcel_id` 与 `sort_credit.void_event_id` 闭环原路回滚与审计留痕。

## 实现决定

- **严格兼容现有强一致底座**：保留 `JdbcClient + Flyway`、既有锁序（见 [STATE.md](../../../tickets/STATE.md#L16)）与 `operation_receipt` 占位校验；禁止破坏现有生成列唯一约束。
- **状态机单一真相**：状态迁移定义保持纯 Java 无副作用，可独立单测覆盖全量合法与非法组合；业务 Service 只通过状态机校验并推进状态。
- **Webhook 安全与幂等**：外部 Webhook 与内部员工/收件人会话路径隔离（不混用员工 Cookie/CSRF），请求体或头部携带 `Idempotency-Key` 与签名头（或配置化测试密钥），并发重放返回首次处理结果。

## 测试决定

- **单元测试**：显式状态机全量合法/非法跃迁单测、`BrandWaybillAdapterFactory` 对多品牌报文及未知品牌报错单测。
- **MySQL + HTTP 集成测试**：Testcontainers MySQL 8.4 验证 Flyway `V20+` 空库与存量数据升级；并发 10 次重复拦截 Webhook 只落一条异常；已交付包裹拒绝拦截；入站作废同步扣回 `sort_credit` 且允许重新入站；计划撤销在未领时全部失效授权、有件已领走时整批 `409` 拒绝。

## 相关链接

- [项目路线图 · Stage 4](../../ROADMAP.md#mvp-过关后怎么补)
- [架构决策 · ADR-047](../../ARCHITECTURE.md#决策记录)
- [全局活记忆 · 锁序与硬约束](../../../tickets/STATE.md)
