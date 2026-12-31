# cf-multi 规格 v0.1.0

Cloudflare 多账号隔离 WebView Dashboard，Flutter Android only，dsh-Go「雾蓝玻璃」UI 语言（对照见 docs/ui-style.md）。

## 硬线
- 每账号一个 AndroidX WebKit MULTI_PROFILE profile（`cf_<accountId>`）；cookie/localStorage/IndexedDB/cache 不跨账号；多账号同时登录、切换不掉会话。
- 设备 WebView 不支持 MULTI_PROFILE = fail-closed 明确报错，绝不共享 profile 回退、绝不 cookie 互换假隔离。兼容底线：只以 `WebViewFeature.isFeatureSupported(MULTI_PROFILE)` 为门（库 API 自 AndroidX WebKit 1.9.0；无官方公布的最低 WebView 版本号，不按版本号设门）；不支持时仅 token 预填 + 提示更新 WebView。
- 密码/token/cookie 原值不进聊天/日志/明文落盘；本地凭据 Android Keystore 单主钥信封加密，无明文回退（encrypt 不可用/回显明文即抛错不写文件，见 lib/core/channel_store.dart）。
- 无遥测、无作者服务器、无远程代码/开关；权限目标仅 INTERNET；零 pub 依赖（仅 Flutter SDK），AndroidX WebKit 为唯一计划原生依赖，采纳前审 license+安全。
- 不生成/提交签名 keystore；debug 构建须标注；release 签名由主侧自备 keystore 并在 android/app/build.gradle 配置 signingConfigs 后再打 release，版本号每 release bump minor。

## 导入路线（研究全文 docs/import-research.md）
1. **WebView 内交互登录（主路线）**：邮箱+密码、TOTP/邮箱/备用码 2FA 可用；SSO 同 WebView 重定向一般留在 profile 内。Google 社交登录在嵌入式 WebView 被 Google 封禁（disallowed_useragent，已验证）——跳过并警告，不做 UA 伪装。Passkey/安全钥 2FA 需 relying-party 域名 Digital Asset Links，第三方 app 无法满足（已验证）——跳过并警告，回退 TOTP/邮箱或 cookie 导入。Turnstile 触发条件未公开（未验证），由用户手动完成，不自动化挑战。
2. **API Token / Global API Key：仅元数据预填，永不冒充 Dashboard 登录**。无文档化的换 web session 路径。verify 端点验活，accounts/zones/memberships 拉元数据预填账号卡；403 优雅降级。Global Key 全权限强警告，引导 scoped 只读 token。token 只在内存会话，不序列化。
3. **Cookie 导入：JSON + Netscape + Header 三格式**，域名绑定 *.cloudflare.com，过期单列，去重，summary 只出 name@domain。Dashboard session cookie 名/域/寿命无官方来源（未验证），不硬编码 allowlist，导入整组后导航 Dashboard 验证（登录页=失效）。写入必须用 profile 自己的 CookieManager（`getInstance()` 是 Default profile，静默错 jar 陷阱）+ flush。
4. **邮箱+密码程序化 POST：不做**。端点未文档化、Turnstile、2FA 分支、锁号风险、原始密码责任。Cloudflare 发布受支持 auth API 后再议。不绕 captcha/2FA。

## 功能 v1
账号列表（增/改名/删/排序/搜索/头像色/登录态 未登录·已登录·失效需重登·未检测 诚实检测）、点开 Dashboard、快速切换、后退/前进/刷新/地址显示、清单个账号数据、元数据导入导出（凭据导出必须加密，口令≥12）。
v1 外：每账号代理、群组编排、协议发送（留接口，后续选项）。

## 接口契约（集成）
- PlatformView viewType `cf-multi/webview`，creationParams {accountId,url,userAgent}；MethodChannel `cf-multi/webview`（goBack/goForward/reload/loadUrl/clearAccountData；回调 onUrlChanged/onTitleChanged/onProgress/onLoginState）。
- MethodChannel `cf-multi/native`：encrypt/decrypt/readFile/writeFile/deleteFile/cryptoAvailable（lib/core/crypto_contract.dart）；envelope v1，PBKDF2-HMAC-SHA256 310000（下限 100000）、AES-256-GCM、salt16/nonce12；换算法须 bump version。
- 模型双轨待统一：UI lib/models.dart 四态 LoginState，core lib/core/account_store.dart 六态（含 loginPending/error）且状态机更严；集成时以 core 为准写 adapter（四态为子集）。

## 隔离验证（真机步骤，未验）
1. 两账号各登录不同 CF 账号，切换来回确认各自会话保持、账号信息不串。
2. 账号 A 清除数据后 B 仍登录；A 回到登录页。
3. 删除账号后重加同名，应为全新未登录 profile（deleteProfile 对 live profile 抛错，须冷启动重试 pending-deletion）。
4. 不支持 MULTI_PROFILE 的旧 WebView 设备：应明确报错且不打开共享 Dashboard。
自动化证据目前仅 core 逻辑测试（store 状态机/导入解析/fail-closed）；WebView 隔离本身真机未验。
