# cf-multi 一键创建只读 Token：官方模板 URL 核实记录

核实日期：2027-01-01。来源仅 `developers.cloudflare.com` 官方文档原文
（浏览器打开核对）。原则：核不到的 key 不发、不编造；dashboard 对
user token 模板中不匹配的条目静默丢弃，故只发官方模板页权限参考表
中列出的短 key。

## URL 格式（已核实）

来源：https://developers.cloudflare.com/fundamentals/api/how-to/account-owned-token-template

- User token 模板：
  `https://dash.cloudflare.com/profile/api-tokens?permissionGroupKeys=[ENCODED_PERMISSIONS]&accountId=*&zoneId=all&name=[TOKEN_NAME]`
- `permissionGroupKeys`：URL 编码 JSON 数组
  `[{"key":"permission_name","type":"read|edit|revoke|run|purge"}]`。
- `accountId`：账号范围（`*` 为全部账号）；本应用预填该账号的
  Cloudflare account id（已知时），未知留空由页面选择。
- `zoneId=all`：全部 zone。`name`：预填名称 `cf-multi read-only`。
- User token 的 key 必须是与权限组 name 精确匹配的短 key，
  不支持权限组 ID，不匹配条目静默丢弃。

## 逐项 key 核实（全部 type=read）

下表 key 均见于上述官方页「Permission reference」表；对应端点见
docs/resources-endpoints.md 与 docs/graphql-usage.md。

| key | scope（官方表） | 覆盖的本应用只读调用 |
|---|---|---|
| `account_settings` | Account | `GET /accounts` 账号列表（官方接受多种，含此项） |
| `account_analytics` | Account | GraphQL 用量 `POST /client/v4/graphql`（Account Analytics Read） |
| `workers_scripts` | Account | `GET /accounts/{id}/workers/scripts` |
| `workers_kv_storage` | Account | `GET /accounts/{id}/storage/kv/namespaces` |
| `d1` | Account | `GET /accounts/{id}/d1/database` |
| `workers_r2` | Account | `GET /accounts/{id}/r2/buckets` |
| `zone` | Zone | `GET /zones` |
| `dns` | Zone | `GET /zones/{id}/dns_records` |

注意：官方 R2 短 key 是 `workers_r2`，不是 `workers_r2_storage`
（后者未见于官方模板参考表，不发）。

## 未核实 / 排除（显式）

- `user_details`：权限组「User Details Read」存在（官方权限参考
  https://developers.cloudflare.com/fundamentals/api/reference/permissions/ ），
  本应用 `GET /user` 需要它；但其短 key 未列入官方模板参考表，
  未核实，故不发。UI 明示：若未自动勾选，手动补
  User > User Details > Read。
- `analytics`（Zone analytics）：本应用无 zone 级 analytics 调用，
  不发（最小权限）。
- Metadata Read 细分（Workers KV Storage Metadata Read /
  D1 Metadata Read / Workers R2 Storage Metadata Read）：官方模板
  短 key 粒度只有整组 Read，模板勾选的是普通 Read 组，略宽于
  metadata-only；UI 文案与本记录明示，用户可在页面改选更细权限。

## 行为边界

- 在该账号隔离 WebView（MULTI_PROFILE profile）内打开，不用系统
  浏览器、不串账号；非 allowlist URL 拒绝加载。
- 创建后用户手动复制 Token 回资源页既有输入框；不自动抓取、
  不读页面内容、不保存（保存仍走既有 opt-in 加密流程）。
