# cf-multi 资源与额度：Cloudflare 官方端点核实记录（P1 slice B）

核实日期：2027-01-01。来源仅 `developers.cloudflare.com` 官方文档（浏览器检索/打开原文）。
原则：核不到的端点、字段、额度数字一律标「未核实/无接口」，不编造、不调用。
本切片请求边界：只 `GET https://api.cloudflare.com/client/v4/...`、不跟随重定向、
`Authorization: Bearer <API Token>`；Global API Key 不保存（见下）。

## 已核实（verified）— 本切片实际调用

| 资源 | 方法与路径（相对 `/client/v4`） | 分页 | 官方接受权限（至少其一，取最小只读） | 官方文档 |
|---|---|---|---|---|
| Token 验证 | `GET /user/tokens/verify` | — | （验证自身状态） | https://developers.cloudflare.com/api/user/tokens/ ；https://developers.cloudflare.com/fundamentals/api/get-started/create-token/ |
| 用户 | `GET /user` | — | `User Details Read` | https://developers.cloudflare.com/api/resources/user/methods/get/ |
| 账号列表 | `GET /accounts` | `page`/`per_page` + `result_info` | 官方页列出多种可接受权限（含 `Account Settings Read`），未核实单一必需权限，不宣称必需 | https://developers.cloudflare.com/api/accounts/methods/list/ |
| Zones 列表 | `GET /zones`（可带 `account.id` 过滤） | `page`/`per_page` + `result_info` | `Zone Zone Read`（Zone > Zone > Read） | https://developers.cloudflare.com/api/typescript/resources/zones/methods/list |
| DNS 记录列表 | `GET /zones/{zone_id}/dns_records` | 默认 offset：`page`/`per_page` + `result_info`（带 cursor 时才走 cursor 分页，本切片不用 cursor） | `DNS Read`（Zone > DNS > Read） | https://developers.cloudflare.com/api/resources/dns/subresources/records/methods/list |
| Workers 脚本列表 | `GET /accounts/{account_id}/workers/scripts` | 官方示例未示分页参数；本切片仅在响应带 `result_info.total_pages>1` 时才续页 | `Workers Scripts Read`（另有 Workers Metadata Read-Only 等可接受） | https://developers.cloudflare.com/spectrum/how-to/route-traffic-to-a-worker/ |
| KV 命名空间列表 | `GET /accounts/{account_id}/storage/kv/namespaces`（旧 `/workers/namespaces` 路由已弃用，不用） | `page`/`per_page` + `result_info` | `Workers KV Storage Metadata Read`（最小；另有 Workers KV Storage Read） | https://developers.cloudflare.com/api/resources/kv/subresources/namespaces/methods/list/ ；弃用说明 https://developers.cloudflare.com/fundamentals/api/reference/deprecations/ |
| D1 数据库列表 | `GET /accounts/{account_id}/d1/database` | `page`/`per_page` + `result_info` | `D1 Metadata Read`（最小；另有 D1 Read） | https://developers.cloudflare.com/api/resources/d1/subresources/database/methods/list |
| R2 桶列表 | `GET /accounts/{account_id}/r2/buckets` | cursor 分页：`cursor`/`per_page`，用返回的 cursor 取下一页（cursor 在响应中的确切位置官方页未直示，解析容错多处查找，找不到即停并标 truncated） | `Workers R2 Storage Metadata Read`（最小；另有 Workers R2 Storage Read） | https://developers.cloudflare.com/api/typescript/resources/r2/subresources/buckets/methods/list ；https://developers.cloudflare.com/api/r2/ |

解析字段（仅取官方页示出或既有 TokenImport 已解析的字段，缺失即空，不猜）：
zone `id/name/status/account.id/plan.name`；DNS `id/type/name/content/ttl/proxied/priority`；
Worker `id/tag/created_on/modified_on/compatibility_date`；KV `id/title/jurisdiction`；
D1 `uuid/name/file_size/created_at/jurisdiction`（`file_size` 单位官方页截断未示，UI 只标「接口原值」，不宣称字节）；
R2 `name/creation_date/location/jurisdiction`；user `id/email`；account `id/name`。

## 用量/额度（quota）— 已核实存在，但本切片不调用

GraphQL Analytics API 统一入口为 `POST https://api.cloudflare.com/client/v4/graphql`，
需要 `Account Analytics Read` 权限（Account > Account Analytics > Read）。
本切片与方案第 5 项的请求边界是「只 GET」，POST 与该边界冲突，故下列用量
一律以显式「无接口（只-GET 边界内）」条目呈现，不发请求、不编造数字。
如主号裁决放宽为「只读 POST GraphQL」，再按下列已核实数据集接线。

| 用量 | 已核实数据集/来源 | 状态 | 官方文档 |
|---|---|---|---|
| Workers 请求量 | GraphQL `workersInvocationsAdaptive`，`sum.requests/errors/subrequests` | 已核实数据集；需 POST，本切片不调用 | https://developers.cloudflare.com/analytics/graphql-api/tutorials/querying-workers-metrics |
| KV 操作/存储 | GraphQL `kvOperationsAdaptiveGroups` / `kvStorageAdaptiveGroups`（保留 31 天） | 已核实数据集；需 POST，本切片不调用 | https://developers.cloudflare.com/kv/observability/metrics-analytics |
| R2 操作/存储 | GraphQL `r2OperationsAdaptiveGroups` / `r2StorageAdaptiveGroups`（最长 31 天） | 已核实数据集；需 POST，本切片不调用 | https://developers.cloudflare.com/r2/platform/metrics-analytics/ |
| D1 行读/行写/存储 | 官方称 D1 计费指标（rows read/written、total storage）源自 GraphQL Analytics API，但本次核实未取得数据集名 | 数据集名未核实；不调用、不猜名 | https://developers.Cloudflare.com/d1/observability/billing/ |
| R2 账号级存储/对象数 | 官方 API 页有「Get Account-Level Metrics」（standard/infrequentAccess 的 objects/payloadSize/metadataSize），但抓取原文未直示请求路径 | 路径未核实；不调用、不猜路径 | https://developers.cloudflare.com/api/typescript/resources/r2/subresources/buckets/subresources/metrics/methods/list |
| 免费版限额对照表 | 本次未逐项核实各产品免费限额数字 | 不呈现限额数字，避免过期/编造 | — |
| GraphQL 权限名 | `Account Analytics Read` | 已核实 | https://developers.cloudflare.com/analytics/graphql-api/getting-started/authentication/api-token-auth ；https://developers.cloudflare.com/fundamentals/api/reference/permissions/ |

额度区实际呈现的数字仅为只读列表的本地聚合（zone/Worker/KV/D1/R2 计数、
D1 `file_size` 原值合计），并注明来源端点与拉取日期；这不是官方用量/限额。

## Token 保存裁决（方案第 5 项）

- 默认不保存：一次性拉取，Token 只在内存。
- 用户显式勾选 opt-in 后，才加密保存到 `tokens.v1`（既有 EncryptedFileKvStore
  单主密钥信封，与 `accounts.v1` 物理分离）；可随时删除，删除后恢复不落盘。
- Global API Key 权限过大：禁止保存（存储层硬拒绝 GLOBAL_KEY 类别与 `cfk_` 前缀），
  只许一次性使用（本页甚至不提供 Global Key 输入）。
- 最小权限文案只列上表已核实的只读权限名；`Account Analytics Read` 仅在将来
  放宽 GraphQL POST 时才需要，本切片不要求用户勾选。
