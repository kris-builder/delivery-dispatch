# F Linux CI、浏览器回归与面试交付

**所属 Spec** [courier/0001-trip-delivery-workbench.md](../../../docs/specs/courier/0001-trip-delivery-workbench.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** 汇总 A–E 完成后的集成版本。 初始产品基线 `93d8149`。

## 必读范围（精准指针）

- 根规则、`tickets/STATE.md` 与上文 Spec。工程、架构和数据库规范按顶部目录切片阅读。
- [面试演示改造交接单](C:/Users/L/.codex/visualizations/2026/12/12/01a268b1-ae03-7542-a88d-30e52e5310a4/delivery-handoff.md) 的 F 节为完整验收条件。

## 业务结果

Linux Compose 能无个人密钥验证登录、造数、真实查件和确定性客服；README 首屏可按真实流程演示。G 保留为交接单中的专项实验计划。

## 验收场景

- [ ] 保留后端 verify、JaCoCo、前端检查、Python 测试与确定性评测、目录校验。独立 Compose 冒烟等待五服务，经 nginx 验证，保留脱敏诊断并清理隔离项目。
- [ ] README 记录真实启动、实际截图、复验和现有限制。逐批留证，区分开发自检、独立审查、合批验证、CI、用户亲测与外部依赖。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**：
- **复审结论**：

## 交接摘要

- 先用当前实现复现，再补针对性回归。以实际运行证据区分内存、真实服务和外部依赖；使用隔离端口与库，不推送、不合并、不调用付费模型。

## 偏差登记与知识晋升

- **偏离原 Spec 的改动**：开工前无。
- **需晋升的长期规则**：开工前无。

## 改造前基线证据（北京时间 2026-12-12）

- **基线** GitHub `main` 与本地均为 `93d81494f6a4548fb0c5026e27040c306a4a5455`。基线工作树干净。
- **前端本地检查** 在 `web/` 执行 `node --test tests/*.test.*` 与 `npm run build`，均退出 0。49 项通过，0 失败或跳过。该组包括源码/行为测试及构建。
- **真实服务和库** 在独立 Compose 项目 `delivery-interview-baseline`、Web 5520、独立 MySQL 库执行 `up -d --build --wait --wait-timeout 120` 后运行当前 `seed-showcase-demo.ps1`，完成 8 票，退出 0。脚本的合成上门约定直接写库，其余履约走真实 HTTP。
- **MySQL 实际值** `SELECT stage, holder_kind, COUNT(*) FROM parcel GROUP BY stage, holder_kind` 返回 `DELIVERED/RECIPIENT = 1`、`IN_STATION/NETWORK = 4`、`OUT_FOR_DELIVERY/WORKER = 1`、`PENDING_STATION_RETURN/WORKER = 2`。凭证路径通过 nginx 请求实际返回 `404 text/html`。
- **浏览器实证** 本机 Edge 独立会话，1440×900 调度登录后为最新批次 8 票发 8 次单票查询，模拟结算呈现与实际待返站状态冲突的虚假签收罚款。390×844 收件人走标准 OTP，打开 `000726080001`，SSE 返回 HTTP 200、按北京时间显示实际当面交接、`holderKind=RECIPIENT`、`actualDelivery.kind=DELIVERED_TO_RECIPIENT`、`degraded=false`。首次快捷登录成功但脚本正则过窄，已改为断言返回的具体事实；一次快速重复启动在登录阶段超时。
- **离线模拟** 在 AI 镜像内 `--network none` 调用 `run_mode(cases, None)`，现有夹具 120/120，仅移除 pickup 工具不提供的 `actualDelivery` 后 108/120，失败为 actual-home 与 actual-locker 各 6 题。未改评测文件或报告。
- **外部依赖** 镜像构建实际拉取依赖。客服使用规则模式，未调用外部模型。基线证据不能替代变更后真库、联调、浏览器及独立审查。

- **返站与关趟基线** 独立演示库 HTTP 实测：关趟先返回 409 且冲突含 `000726080003`。操作员收回后，MySQL `stage / holder_kind / DELIVERY_FAILED 数 / STATION_RETURN_RECEIVED 数` 从 `PENDING_STATION_RETURN / WORKER / 1 / 0` 变为 `STATION_RETURNED / NETWORK / 1 / 1`。调度待返站 total 从 2 变 1。同键同请求返回完全相同的 200 响应，同键改运单与新键重复均 409。其余未结件另行实际收回或装车回库后，关趟 200 CLOSED。基线仅 HTTP 验证返站变更，浏览器及跨网点负例仍需 E 的验收版本验证。
- **结算写入口基线** 实际通过 API 计提 `000726080001` 2.40，用独立合成运单 `000726080007` 执行 -3.00 扣减及 +3.00 冲正。审批以同键重放返回同一流水；MySQL 只含三条相应记录，扣减金额仍为 -3.00，冲正指向扣减流水。基线结算页面仍使用内置模拟数据。
