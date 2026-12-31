# CF Multi

Cloudflare 多账号隔离 WebView 控制台：Flutter 安卓软件，每账号一个隔离原生
WebView profile（AndroidX WebKit `MULTI_PROFILE`），多账号同时登录
Cloudflare Dashboard、切换不串号。界面语言照 dsh-Go 提炼（雾蓝玻璃）。

规格见 [SPEC.md](SPEC.md)，账号导入研究见
[docs/import-research.md](docs/import-research.md)，UI 对照见
[docs/ui-style.md](docs/ui-style.md)。

> 非 Cloudflare 官方应用，与 Cloudflare, Inc. 无关联。

## 账号导入路线（研究结论）

- **主路线**：隔离 WebView 内交互登录（邮箱+密码 / TOTP）。
- **API Token / Global API Key**：只在内存中验证并预填邮箱 / Account ID，
  验证后立即清除、不落盘；**永远不是 Dashboard 登录**。
- **Cookie 导入**：JSON / Netscape / Header 三格式，域名限
  `*.cloudflare.com`，落对应账号 profile 的 CookieManager，导入后待导航验证。
- **不实现**：程序化密码 POST（无文档、Turnstile/2FA、锁号风险）；
  Google 社交登录（嵌入 WebView 被封）与 passkey（需 Digital Asset Links）
  跳过并在应用内警告，不伪造 UA。

## 安全边界

- 权限仅 `INTERNET`；无遥测、无作者服务器、无远程代码/远程开关。
- 密码不保存；Token 不落盘；Cookie 只存在各账号隔离 profile。
- 本地数据 Android Keystore 单主钥 AES-256-GCM 信封加密，拒绝明文回退；
  存量钥不可用时永不删钥重建。元数据导出用口令信封
  （PBKDF2-HMAC-SHA256 310k + AES-256-GCM，口令 ≥12），不含任何凭据。
- `allowBackup=false`；设备 WebView 不支持 `MULTI_PROFILE` 时 fail-closed
  明确报错，禁止共享 profile 兜底串号。

## 构建

版本组合整套对齐已验证 sibling 项目（dsh-go-android），不要单点升级：

| 组件 | 版本 |
|---|---|
| Flutter | 3.47.7（Dart 3.13.x，`sdk: ^3.13.4`） |
| Gradle | 9.3.1（CI 现场生成 wrapper，jar 不入库） |
| Android Gradle Plugin | 9.1.0 |
| Kotlin | 2.4.0 |
| JDK | 17（Temurin） |
| compileSdk / targetSdk | Flutter 默认（36） |
| minSdk | 23 |

依赖只有两个：`androidx.webkit:webkit:1.15.0`（Apache-2.0，运行时）与
`junit:junit:4.13.2`（仅单测）；Dart 侧零 pub 依赖。

CI：推送 `main` 或手动触发 `.github/workflows/build-apk.yml`，依次跑
配置解析门 → `flutter analyze` → `flutter test` → Kotlin 单测 →
构建 **debug APK** → apksigner 验签 → 上传 artifact
（`cf-multi-<版本>-debug.apk` + `SHA256SUMS`，版本读自 `pubspec.yaml`）。

本地：

```bash
flutter pub get
flutter analyze
flutter test            # 或 dart test/core_test.dart && dart test/adapter_test.dart
python3 tooling/check_config_parse.py
flutter build apk --debug
```

## 签名

本项目不生成、不携带任何 keystore。CI 产物是 **debug 签名**包，仅供真机
验证；`release` buildType 目前也指向 debug 签名，**不可原样发布**。
正式签名由机主用自有通用签名钥匙完成（secrets 不进仓库、不进聊天）；
接入时照 sibling 的做法：仓库级 secrets + 构建内单 job 签名 +
keystore 解码后 SHA-256 校验。

## 真机验证步骤（尚未完成）

以下均未在真机验证，CI 绿不等于真机交付：

1. 双账号分别登录 Dashboard，切换后各自保持登录、Cookie/存储不串。
2. 删账号后冷启动，profile 确实删除（或待删队列冷启动重试成功）。
3. 老 WebView（不支持 `MULTI_PROFILE`）打开应用：明确报错、拒绝导入
   Cookie，不写入共享 profile。
4. Keystore 信封 roundtrip：杀进程重开，账号清单与设置完好；
   导出元数据 → 清数据 → 导入恢复，旧账号 profile 被删、无孤儿。
5. Cookie 导入后打开控制台，登录态经导航验证正确落位（过期跳登录页
   显示「已过期」）。
6. 登录态「已登录」判定：当前原生只报 `unknown`/`expired`，不凭 URL
   假报已登录；已登录检测待真机会话 cookie 名实测后补。

## 许可

尚未选定 LICENSE。建议：自用优先可暂不加（默认保留所有权利）；
若要公开分发，建议 MIT 或 Apache-2.0（与依赖协议兼容）。
