# 项目路线图

本页记录已交付里程碑、已移除能力与当前待办。业务与技术入口分别见[项目手册](PROJECT.md)、[模块设计](MODULES.md)、[架构设计](ARCHITECTURE.md)、[数据库设计](DATABASE.md)、[工程规范](ENGINEERING.md)；实时基线与硬约束见 [STATE.md](../tickets/STATE.md)。

## 当前阶段与开工入口

**当前主线基线：`V42__restore_pending_returns_and_assignment_events.sql`（PR #58 已合入，`3501982`）。** 当前 `tickets/active/` 为空，无活跃开发切片。

## MVP 过关后怎么补

> 下表汇总项目从 MVP 到精简收口的全部阶段里程碑（已归档票据见 `.archive/tickets/`）。

| 阶段 / 批次 | 核心交付 | 状态与依据 |
| --- | --- | --- |
| **MVP（Wave 1–2）** | 网点片区、员工/收件人双会话隔离、入站扫码/补分/隔离、直派与领件、返站跟进、收件人查件 | 已交付并经浏览器 E2E 验收 |
| **Stage 2 · 驿站轻量协作** | 分拨批次、批签/差异（20/18/1/1）、拒收回交、备货与自取核销、改上门诉求 | 已交付（后经 ADR-050 去转运司机） |
| **Stage 3 · 基础动态 ETA** | 停靠顺序、基础估时与回放 | **已移除**（ADR-048 / V36） |
| **Stage 4 · FSM / 多品牌 / 拦截 / 批量离线** | 显式状态机、`BrandWaybillAdapter`、电商拦截 Webhook、入站作废、离线/批量扫码与 `homeOnly` 拦截 | 已交付（V20–V22） |
| **Stage 5 · Redis 治理** | GEO 驿站电子围栏、热点只读缓存（代际失效）、Redisson 分布式锁、拦截 SSE 提醒 | 已交付（V24，在途位置已随 V36 移除） |
| **Stage 6 · Outbox / RocketMQ / 派费对账** | `outbox_event`、`mq_consume_dedup`、滞留预警、DLQ 重放、只追加 `settlement_ledger`、T+1 对账 | 已交付（V25–V26） |
| **Stage 7 · 工程治理与压测** | 隔离线程池、`sentinel-core` 限流熔断、`X-Trace-Id` MDC 透传、JMeter 基准报告 | 已交付（V27，PR #32） |
| **Stage 8 · Python AI 智能客服** | `FastAPI + LangGraph` 客服与 120 用例 Eval | **已移除**（ADR-049，保留收件人查件） |
| **V28–V34 · 体验与工程打磨** | 全量运单分页、脱敏姓名/电话/时间线操作人、6 位取件码（Redis Lua 防爆破）、真实本地签收凭证、Prometheus 与 6 场景性能实验报告 | 已交付（PR #34–#50） |
| **现场演示与精简批次** | 现场新预报与历史返站隔离、取消人工关趟、体验精简（移除 ETA/AI/死偏好）、移除转运司机（V38） | 已交付（PR #39 / #43–#44 / #51–#56） |
| **配送精简与纠错（B0–B6 + V42）** | V39 出勤（请假/替班）、V40 直记负责人与 `pickup_event_id`、V41 删除草案/班次/趟次表、V42 修复问题回库与分配事件一致性 | 已交付（PR #57–#58，`3501982`） |

## 员工身份与业务入口验收

各岗位真实业务 HTTP 入口与权限隔离矩阵见[工程规范 · 岗位与资源授权](ENGINEERING.md#用户认证和权限设计)；本地演示、前端单测、后端 Testcontainers 与浏览器 E2E 命令统一见 [README](../README.md#6-本地验证与测试入口)。

## 当前待办与外部联调

| 类别 | 内容 |
| --- | --- |
| 外部联调未验证 | 真实硬件扫码枪、真实承运商签名密钥、外部 RocketMQ Broker、外部 XXL-JOB 管理端、对象存储（当前为本地私有卷）。 |
| 待确认 / 待复跑 | ① S10 司机兼岗演示账号收敛（涉及共享夹具与大量测试）；② 地址补分与发布并发、跨收件人越权与会话失效按需补跑整批 E2E；③ 本机残留 `ai-agent-service/` `.venv`、`logs/`、`.env.demo-*` 与历史 worktree/已合入分支按需清理。 |
| 延后二期切片 | 见 `tickets/backlog/`（入站破损/延迟/作废增量、员工开户/重置/停用、片区/驿站管理写入口）。 |
| 文档与性能复测 | 现行性能数字见 [PERFORMANCE_EXPERIMENTS.md](PERFORMANCE_EXPERIMENTS.md)；V41/V42 精简后如需最新基准，可在同条件下复跑 `perf/run-experiments.ps1`。 |

## 开工时可以直接给总管的任务

> 主线基线 `V42`（PR #58 已合入），无活跃子票；新需求请先从 `tickets/backlog/` 或上方「当前待办与外部联调」选题拆票，派工与归档严格按[主协调者操作手册](ORCHESTRATION.md#主协调者专用)执行。
