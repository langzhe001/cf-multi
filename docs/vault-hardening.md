# 密码库安全加固（v0.7.26）

目标：防内部主动外泄密钥 + 防外部应用强行读取密钥。零新依赖、离线、zero-trust。

## 1. 密钥绑定生物识别

- 密码库文档 `vault.v1` 独立信封 `MigratingVaultEnvelope`，绑定密钥别名
  `cf-multi.vault.v2`：AES-256-GCM、`setUserAuthenticationRequired(true)`。
- 认证窗口 15 分钟（`AUTH_VALIDITY_SECONDS=900`），非 per-use CryptoObject：
  一次解锁内文档多次读写，逐次弹窗只会训练盲点确认。窗口是解锁会话硬上限，
  自动锁定设「永不」也受此限。
- API 30+ `setUserAuthenticationParameters(900, BIOMETRIC_STRONG or
  DEVICE_CREDENTIAL)`；API 23–29 旧 validity-duration（生物/设备凭据均可）。
- StrongBox 优先（API 28+），不可用透明回退 TEE，设置页「密钥绑定」行明示实际状态。
- `setInvalidatedByBiometricEnrollment(false)`，理由明示：新增指纹本身需设备凭据，
  而设备凭据已是接受的认证类型，失效化增益小、却可能静默毁数据；派单线是「不丢数据」。
  若 lz 要改 true，需先做口令备份恢复链演练再切。
- 迁移：旧主密钥密文在首次成功解锁后重加密到绑定密钥，读回验证成功才翻迁移旗标；
  中断时旧/新密文必有一份可读。迁移后拒绝旧密钥解密（防换回旧密文）。
- 无锁屏凭据设备：无法绑定，保持旧主密钥 + 应用口令门，设置页明示未绑定。
- 绑定密钥被系统失效（如清除锁屏）：密文不可恢复是设计结果，恢复路径=口令加密
  备份/密码库导出导入；错误文案明示，绝不静默删数据。

## 2. 内存清零

- `Wipe` 工具；PBKDF2 口令 CharArray 版真实现（UTF-8 编码不经 String，字节缓冲擦除；
  同时修复 Backup.kt 调用不存在重载的既存编译缺口）。
- 派生密钥、明文字节、候选校验哈希用后擦除。
- 残余明示：UI 字段与 VaultEntry 仍是 String（不可擦除，运行时可能复制）；
  字段在对话框关闭后清空由既有路径处理，String 化全链改造留后续。

## 3. 防覆盖层 / 无障碍

- `SensitiveViews.harden`：`filterTouchesWhenObscured`（覆盖层 tapjacking 丢弃触摸）、
  `importantForAccessibility=NO`（无障碍服务读不到秘密；代价：读屏也读不到这些字段，
  周围标签仍可读）、autofill opt-out。
- 密码型输入框由 `CfWidgets.input` 自动硬化（口令/密码/TOTP 密钥/备份口令全覆盖）。
- FLAG_SECURE 既有：密码库页默认开。

## 4. 解锁失败限速

- 持久化计数（旧主密钥加密的 `vault-guard.v1`，不进备份）：2 次免费，
  其后 5s→15s→30s→60s→120s→300s→600s→1800s 封顶；成功清零。
- 时钟回拨不缩短：effective now = max(wall, 历史高水位)。
- 口令校验与平台门失败都计数；限速期内 UI 明示剩余秒数。

## 5. 签名/完整性自检

- 解锁前校验签名证书 SHA-256：主侧可在 `SignatureGuard.EXPECTED_SIGNING_SHA256`
  烘焙发布证书指纹（严格 pin）；未烘焙时 TOFU 首跑 pin（存加密 KV）。
- 不一致/读不到 → 拒绝解锁、明示文案、不删数据。
- 明示边界：挡换签重打包，不挡掌握签名密钥者；debug→release 切换会触发拒绝，
  需清数据后用口令备份恢复——这是有意行为。

## 6. 剪贴板 15 秒

- 敏感复制（密码/TOTP 码/生成密码/加密元数据）15 秒自动清除（原 30），
  API 33+ sensitive 标记，仍等于原值才清。
- Dashboard 复制 URL 剥 query/fragment（防令牌参数外带）。
- 残余：用户关掉自动清除后密码常驻剪贴板（设置项既有，文案明示）；
  进程被杀后定时清除丢失；API<33 无 sensitive 标记。

## 全应用密钥外泄面审计（逐项）

| 面 | 判定 | 证据 |
|---|---|---|
| 日志 | PASS | 全树 Log/println/printStackTrace 零命中；VaultEntry/ApiRequestSpec toString 脱敏；异常静态文案 |
| 剪贴板 | PASS（收口后） | 敏感路径统一 VaultClipboard 15s+sensitive；URL 剥参数；邮箱/ID/占位符字面量非秘密 |
| Intent/导出组件 | PASS | 仅 MainActivity exported、allowBackup=false、cleartext=false；出站 extras 无秘密 |
| 整机备份 | 修复 P1 | 原导出/导入绕过解锁门；现 inventory/export/apply 均要求密码库已解锁。加密 PBKDF2 600k+AES-GCM 不变。journal 仅导入期间存在、旧主密钥加密、含明文快照——残余明示 |
| 模板 | PASS | 占位符白名单无秘密键；零 JS 隔离；抓取不带凭据 |
| MCP | 残余明示 | vault 不可达；token 仅发固定官方端点；读工具自动执行+结果模式脱敏，裸高熵值（如 KV 里存的密钥被读回）脱敏抓不住——建议后续收窄 get_ 类自动放行 |
| 网络 | PASS | token 只去固定端点先校验后挂头不跟重定向；密码只进精确 host 登录页填充，注入前复检 live URL（本轮修竞态） |

## 其它本轮修复

- auto-lock=0 原为永不过期（填充路径无 detach）：改 60 秒硬窗。
- 填充/TOTP 注入前复检 `webView.url`，防门禁弹窗期间页面跳走仍注入。
- 备份路由：`vault.v1` 经绑定信封读写；hint/guard/pin 为设备本地记录不进备份。
  残余：导入中断的 journal 恢复若在迁移后、解锁前发生，vault 写回需认证，
  会 fail-closed 报错而非静默丢弃——需解锁后重试导入。
