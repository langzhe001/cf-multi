# cf-multi 免费版限额：已核实参考值（v0.7.0 Slice A）

核实日期：2027-01-02。来源：资源页结构图 §10 的核实记录（Cloudflare 官方
limits/pricing 文档，`developers.cloudflare.com`）。实现：
`core/QuotaLimits.kt`（纯逻辑常量 + meter/格式化），用量数据来自
`importing/GraphqlUsage.kt`（见 `docs/graphql-usage.md`）。

原则：下表数字是**已核实的免费版参考值**，只用于页面对照呈现，**不是账单
依据**。付费计划限额不同；账号实际计划本应用不查询、不假定。核不到的
限额（如 R2 操作 Class A/B）不写常量、不呈现对照，不编造。

## 已核实参考限额表

| 产品 | 指标 | 免费版参考限额 | 周期 | 常量 | 官方文档 |
|---|---|---|---|---|---|
| Workers | 请求量 | 100,000 | 每日 | `WORKERS_DAILY` | https://developers.cloudflare.com/workers/platform/limits/ |
| KV | 读操作 | 100,000 | 每日 | `KV_READ_DAILY` | https://developers.cloudflare.com/kv/platform/limits/ |
| KV | 写操作 | 1,000 | 每日 | `KV_WRITE_DAILY` | 同上 |
| KV | 删除操作 | 1,000 | 每日 | `KV_DELETE_DAILY` | 同上 |
| KV | 列表操作 | 1,000 | 每日 | `KV_LIST_DAILY` | 同上 |
| KV | 存储 | 1 GB（GB = 1e9 字节） | 总量 | `KV_STORAGE_BYTES` | 同上 |
| D1 | 行读 | 5,000,000 | 每日 | `D1_ROWS_READ_DAILY` | https://developers.cloudflare.com/d1/platform/limits/ |
| D1 | 行写 | 100,000 | 每日 | `D1_ROWS_WRITTEN_DAILY` | 同上 |
| D1 | 存储 | 5 GB（GB = 1e9 字节） | 总量 | `D1_STORAGE_BYTES` | 同上 |
| R2 | 存储 | 10 GB-月（GB = 1e9 字节） | 每月时间平均 | `R2_STORAGE_BYTES` | https://developers.cloudflare.com/r2/pricing/ |

## 周期口径不一致（呈现时必须标注，不可直接相除误导）

- **每日限额 vs 用量窗口**：Workers/KV/D1 的操作限额是每日口径，只有
  「今日」窗口（Workers/R2 为 UTC 当日 00:00 至今、KV/D1 为 UTC 当日日期）
  与之大致同口径；「近7天/近30天」用量若直接除以每日限额会系统性高估，
  页面对照时须注明周期不一致，或只对「今日」呈现百分比。
- **重置边界**：每日限额的官方重置时刻与本应用「今日」窗口的 UTC 边界
  未必完全一致，百分比在边界附近是近似值。
- **R2 存储**：限额是 GB-月（时间平均），页面拿到的是某一时刻的
  payload+metadata 快照字节数；快照除以 10 GB 只是量级参考，不是
  当月计费量。
- **KV/D1 存储**：限额为总量上限，页面为最新快照求和，同口径可比；
  但 D1 存储无 GraphQL 接口（见 `docs/graphql-usage.md`），只能用各库
  `file_size` 本地聚合对照。
- **付费计划**：若账号是付费计划，上表免费限额不适用，对照仅作参考，
  页面文案须保留「免费版参考」字样。

## 未核实 → 不呈现

| 项 | 状态 |
|---|---|
| R2 操作 Class A / Class B 月限额 | 本次未核实：`QuotaLimits` 无对应常量，R2 操作只呈现用量数字、不做限额百分比对照。核实后再加常量与本表行 |
| Pages Functions 请求量限额 | 数据集字段未核实（无接口），限额对照同样不呈现 |
| 带宽/其他产品限额 | 不在本切片范围 |

## meter 语义（core/QuotaLimits.kt）

- `percent = used * 100.0 / limit`（可超过 100），
  `remaining = max(0, limit - used)`。
- 状态：`percent >= 100` → `OVER`；`>= 70` → `NEAR`（含 >90，
  UI 若要 >90 更热的颜色自行按 percent 派生）；否则 `NORMAL`。
- 格式化：`formatCount` 紧凑（`1.2M` 等，一位小数去尾零）、
  `formatCountFull` 千分位全量、`formatBytes` 十进制单位
  （B/KB/MB/GB，GB = 1e9，与常量一致）。
- `trendFractions` 把小时趋势值归一化到 [0,1]（最大值 = 1），
  空/全零安全。
