# 01 趟次最近有效点位

**所属 Spec** [在途位置与剩余路程](../../../docs/specs/presence/0001-trip-location-and-remaining-route.md)

**状态** `ready-for-agent`

**前置依赖 / Worktree** Stage 4 已合入，V22 基线。分支 `codex/presence-0001-01`。复用本人有效趟次、站内按运单查询和保管状态。

## 必读范围

- `AGENTS.md`、`tickets/STATE.md`、本票及所属 Spec 的权限、点位与降级条款。
- `docs/ARCHITECTURE.md` 顶部目录和「在途查件与估时的故障处理」。工程规范中的通用契约、角色权限与开发自检。

## 业务结果

- 配送员工作台获浏览器授权后，为本人有效趟次上报坐标、坐标系、精度和采集时间。服务端拒绝非本人或无效趟次的写入。
- Redis 保存每趟次最新有效点位与服务端接收时间。原子比较采集时间再更新，TTL 按采集时间计算。迟到、重复、过期样本不更新点位或延长 TTL。
- 经授权的本网点员工按运单查看配送员的最近有效点位及采集时间。点位过期、Redis 不可用或运单退出待送路线时，保留可用履约进度，基础 ETA 独立工作。收件人查询与客服响应不返回精确点位。
- Redis 接入和本地隔离配置服务于本票。逆地理编码、站序、剩余路程与增强 ETA、GEO/缓存/Redisson、拦截 SSE 由后续票接续。

## 验收场景

- [ ] 用真实 HTTP、MySQL 和 Redis 验证本人及本网点权限，收件人响应无精确位置。
- [ ] 用真实 Redis 验较新点、迟到、重复、过期点和并发更新，核对 TTL。
- [ ] 验证定位权限拒绝、Redis 降级与趟次或包裹退出待送后的结果，普通查件保持可用。
- [ ] 用合成账号和点位联调工作台与网点查件，记录前端测试、构建和可复验的浏览器结果。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**：
- **复审结论**：
