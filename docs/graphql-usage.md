# cf-multi GraphQL 用量：Cloudflare 官方数据集核实记录

核实日期：2027-01-01（窗口/小时趋势/限额参考补充：2027-01-02）。来源仅 `developers.cloudflare.com` 官方文档（浏览器检索/打开原文）。
原则：核不到的数据集、字段、聚合方式、限额数字一律标「未核实/无接口」，不编造、不调用。
本切片请求边界：只读 `POST https://api.cloudflare.com/client/v4/graphql`（单一固定 URI、
不跟随重定向、`Authorization: Bearer <API Token>`、固定查询模板 + 变量
`accountTag`/时间范围，无用户查询注入）。实现：`importing/GraphqlUsage.kt`。

## 入口与权限（已核实）

| 项 | 已核实内容 | 官方文档 |
|---|---|---|
| 入口 | `POST https://api.cloudflare.com/client/v4/graphql`，`Authorization: Bearer <API_TOKEN>`、`Content-Type: application/json`，body 为 `{"query": ..., "variables": {...}}` | https://developers.cloudflare.com/analytics/graphql-api/tutorials/querying-workers-metrics |
| 权限 | Account > Account Analytics > Read（自定义 Token 第二级选 Account Analytics、第三级 Read） | https://developers.cloudflare.com/analytics/graphql-api/getting-started/authentication/api-token-auth |

## 已核实并实际查询的数据集

| 用量 | 数据集 | 已核实的过滤/字段/聚合 | 周期与保留 | 官方文档 |
|---|---|---|---|---|
| Workers 请求量 | `workersInvocationsAdaptive` | `filter: {datetime_geq, datetime_leq}`（示例另有 `scriptName` 过滤，本实现省略以取账号总量、按 `dimensions { scriptName }` 分组本地求和，行数达 limit 10000 标 truncated）；`sum { requests errors subrequests }`；`dimensions { datetime scriptName status }` | 示例为一天范围；本实现查今日（UTC 当日 00:00 至今）/近7天（now-7d 至今）/近30天（now-30d 至今），datetime 精确范围 | https://developers.cloudflare.com/analytics/graphql-api/tutorials/querying-workers-metrics |
| KV 操作 | `kvOperationsAdaptiveGroups` | 账号级示例：`filter: {date_geq, date_leq}`（无 namespaceId 即全账号 read/write/delete/list）；`sum { requests }`；`dimensions { actionType }`（单命名空间示例另有 `namespaceId` 过滤与 `date` 维度） | 保留/可查过去 31 天；日期粒度：今日 = UTC 当日、近7天 = 含今日 7 个 UTC 日期、近30天 = 含今日 30 个 UTC 日期，均如实标注 | https://developers.cloudflare.com/kv/observability/metrics-analytics |
| KV 存储 | `kvStorageAdaptiveGroups` | `max { keyCount byteCount }`；`dimensions { date }`；`filter: {date_geq, date_leq, namespaceId}`（单命名空间示例） | 保留 31 天；本实现取 30 天内每命名空间最新一天求和 | https://developers.cloudflare.com/kv/observability/metrics-analytics |
| D1 行读/行写 | `d1AnalyticsAdaptiveGroups` | 数据集名与 `accountTag` 必填已核实；示例 `filter: {date_geq, date_leq, databaseId}`、`sum { readQueries writeQueries }`、`dimensions { date databaseId }`；指标表另列字段名 `rowsRead`/`rowsWritten`/`queryBatchResponseBytes`/`queryBatchTimeMs`/`databaseSizeBytes` | 保留 31 天；日期粒度，窗口标注同 KV（今日/近7天/近30天） | https://developers.cloudflare.com/d1/observability/metrics-analytics/ |
| R2 操作 | `r2OperationsAdaptiveGroups` | `filter: {datetime_geq, datetime_leq, bucketName}`，官方明示去掉 `bucketName` 即账号级总览；`sum { requests }`；`dimensions { actionType }`；字段表另列 `actionStatus/bucketName/objectName/responseStatusCode/datetime` | 最长查 31 天；本实现查今日/近7天/近30天（datetime 范围同 Workers） | https://developers.cloudflare.com/r2/platform/metrics-analytics |
| R2 存储 | `r2StorageAdaptiveGroups` | `max { objectCount uploadCount payloadSize metadataSize }`；`dimensions { datetime }`；`orderBy: [datetime_DESC]`；存储字段表列 `bucketName/payloadSize/metadataSize/objectCount/uploadCount/datetime` | 最长查 31 天；本实现取 30 天内每桶最新快照求和 | https://developers.cloudflare.com/r2/platform/metrics-analytics |

聚合方式说明（实现选择，非官方原文，失败时该区隔离报错、不回退猜测）：

- KV 存储按 `dimensions { date namespaceId }` 分组：`namespaceId` 是已核实的过滤字段，
  作为维度未在官方示例中出现；若 API 拒绝，KV 存储区单独报错，其余区不受影响。
- R2 存储按 `dimensions { datetime bucketName }` 分组：`bucketName` 在官方存储数据集
  字段表中列出，作为维度未在示例中出现；同上隔离报错。
- D1 `sum { rowsRead rowsWritten }`：字段名已核实（指标表），`sum` 聚合与示例中
  `sum { readQueries writeQueries }` 同形；若 API 拒绝，D1 区单独报错。

## 小时趋势（Workers，近24小时）

- 独立查询 `CfUsageWorkersHourly`：同一已核实数据集
  `workersInvocationsAdaptive`、同一 datetime 过滤（now-24h 至今）、
  `sum { requests }`，按 `dimensions { datetime scriptName }` 分组。
  `datetime` 是官方 Workers 指标教程中已核实的维度；本地按 UTC 小时
  分桶为 24 个桶（以当前小时起点为最后一桶），跨脚本求和。
- `dimensions { datetimeHour }` **未在官方文档中核实**，不查询、不猜测。
- 自适应粒度（adaptive granularity）可能返回比一小时更粗的行；每行
  整体落入其 `datetime` 起始小时的桶，因此小时桶是**近似值**，不是
  精确的逐小时计数。
- `datetime` 无法解析的行忽略；无可解析的桶内行 → 小时趋势为空
  （UI 明确呈现「无数据」，不画零线）；有行但全为 0 → 24 个零桶。
- 失败隔离：小时查询失败只填 `hourlyError`，不影响各 section；
  行数达 limit 10000 标 `hourlyTruncated`。

## 用量窗口（v0.7.0 Slice A）

操作类 section（Workers/KV 操作/D1 行读行写/R2 操作）各查三窗口，
带稳定 `key`（workers/kv_ops/d1_rows/r2_ops）与 `window`
（TODAY=今日/D7=近7天/D30=近30天）：

- datetime 数据集（Workers/R2 操作）：今日 = UTC 当日 00:00 至今，
  近7天 = now-7d 至今，近30天 = now-30d 至今。
- date 数据集（KV 操作/D1）：今日 = UTC 当日日期，近7天 = 含今日
  7 个 UTC 日期，近30天 = 含今日 30 个 UTC 日期。
- 存储快照（kv_storage/r2_storage）与无接口条目（d1_storage/pages）
  `window = null`：最新状态，不是窗口总量。
- periodLabel 携带精确 UTC 边界，如实标注口径。

## 未核实 → 显式无接口（不查询、不编造）

| 用量 | 状态 | 依据 |
|---|---|---|
| Pages Functions 请求量 | 数据集名 `pagesFunctionsInvocationsAdaptiveGroups` 仅在官方数据本地化清单中出现；Pages Functions 指标页只给出调用状态的 GraphQL 字段名（`success`/`clientDisconnected`/`scriptThrewException`/`exceededResources`/`internalError`）与面板说明，未给出数据集的过滤/聚合查询形状 → 无接口条目 | https://developers.cloudflare.com/data-localization/metadata-boundary/graphql-datasets/ ；https://developers.cloudflare.com/pages/functions/metrics/ |
| D1 存储 | 数据集 `d1StorageAdaptiveGroups` 与字段 `databaseSizeBytes`（字节、数据库最大大小）已核实，但聚合方式（max/sum）与维度未在官方示例中出现 → 无接口条目；各库 `file_size` 本地聚合仍在额度汇总中呈现 | https://developers.cloudflare.com/d1/observability/metrics-analytics/ |
| 免费版限额对照 | 已核实为参考值（2027-01-02，结构图 §10），见 `docs/quota-limits.md`；呈现时标注周期口径不一致（每日限额 vs 近7天/近30天窗口、R2 GB-月 vs 快照），R2 操作 Class A/B 限额未核实、不呈现对照 | 见 `docs/quota-limits.md` |
| R2 带宽 | `r2BandwidthUsageAdaptiveGroups` 与 `sum { bytesUpload bytesDownload }` 已核实存在，但不在本切片用量范围（操作/存储）内，未查询 | https://developers.cloudflare.com/r2/platform/metrics-analytics |

## 实现边界（与代码一致）

- 每区/每窗口一个 POST（操作 4 类 ×3 窗口 + 存储 2 + 小时趋势 1 = 15 个 POST、
  16 个 section），单区失败（无权限、GraphQL errors、429 退避耗尽、解析、网络）
  只影响该区（小时趋势失败只填 `hourlyError`）；部分 data + errors 不静默采信，该区报错并带服务端消息（Token 脱敏、截断）。
- 429： honoring `Retry-After`（秒，钳制 0–30s），否则指数退避 1s/2s/4s，有界重试 3 次。
- 用量结果只在内存呈现（随「拉取资源」同 Token 拉取），不写入 `resources.v1` 快照
  （快照模型不在本切片可改文件内）；离线快照仍显示原额度条目与拉取时间。
- Token 仍走既有规则：默认不保存，opt-in 才进 `tokens.v1`；Global API Key 禁止保存。
