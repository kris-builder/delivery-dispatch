# Profile 矩阵与演示边界

审查报告 R9 的整改交付：把「哪些 profile 能开什么后门」写成一张表，并让生产启动断言机器可执行。

| Profile | 用途 | 开启的能力 | 禁止共存 |
| --- | --- | --- | --- |
| `local` | 本机开发/演示基座 | 读 `.env` 的 MySQL/Redis 端口与口令；Flyway 迁移 | — |
| `identity-demo` | 员工演示账号 | 装载两网点/两驿站/合成员工；临时密码由 `delivery.demo.temporary-password` 注入 | `prod` |
| `recipient-demo` | 收件人演示会话 | OTP 写入本地 inbox 目录（`delivery.recipient.demo-inbox`），免短信通道 | `prod` |
| `demo-showcase` | 一键演示数据 | 免改密重置 `dispatcher-zhou`/`operator-xu`/`courier-chen`；补当日班次；回填驿站取件码 | `prod` |
| `prod` | 生产 | 仅真实身份/短信/对象存储通道 | 上述全部演示 profile |

## 启动断言（机器可执行）

`org.example.delivery.web.ProdSafetyCheck`（`@Profile("prod")`）在 Bean 初始化期 fail-fast：

1. `prod` 与 `identity-demo` / `recipient-demo` / `demo-showcase` 任一共存 → 启动失败；
2. `delivery.demo.temporary-password` 等于默认演示口令 `Demo1234!` → 启动失败；
3. `delivery.ai-support.internal-token` 等于默认内部令牌 `local-ai-internal-token` → 启动失败。

即：演示后门不是「约定不要开」，而是「开了就起不来」。

## 会话与口令口径

- 员工与收件人会话互斥：同一浏览器同时只保留一类会话（登录页会提示「当前使用收件人会话」），这是演示壳的单会话设计，不是 TTL 过期；`demo-showcase` 下会话超时 2h。
- 演示临时密码仅用于 `identity-demo` 首次登录改密流程；`demo-showcase` 的三个一键角色免改密，密码仍来自环境变量而非硬编码。
- 取件码、手机号、门牌地址在 AI Facade 与收件人公开接口中按字段剥离，见 [THREAT-MODEL.md](THREAT-MODEL.md)。

## 复跑提示

并行 worktree 使用独立 Compose 项目与空闲端口（`.env` 的 `MYSQL_HOST_PORT` / `REDIS_HOST_PORT` / `DELIVERY_API_PORT`），避免共享演示库被彼此 seed 污染。