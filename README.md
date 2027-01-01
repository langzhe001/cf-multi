# cf-multi native (v0.2.22)

原生版：纯 Kotlin + Android Views 重写，替代 Flutter 版（v0.1.15 已从本仓移除）。
同包名 `io.github.cfmulti.cf_multi`、versionCode 34，直接覆盖安装 Flutter 版
即可，账号/设置/登录态数据格式字节兼容、零迁移（见 docs/data-compat.md）。
当前 APK 为 debug 签名（未配正式签名密钥），仅供自用安装，勿对外发布。


Pure native Kotlin + Android Views rewrite of cf-multi (Cloudflare multi-account
isolated WebView). Zero third-party runtime dependencies except AndroidX WebKit
(MULTI_PROFILE per-account profiles). No Compose/appcompat/material.
Same package `io.github.cfmulti.cf_multi`, versionCode 34: install-over the
Flutter v0.1.15 build keeps accounts/settings/login state (storage format,
Keystore single-master envelope, ui-state/settings and WebView profile naming
are byte-compatible; see docs/data-compat.md).

- minSdk 23 / targetSdk 36 / compileSdk 36, INTERNET permission only
- Gradle 9.3.1 / AGP 9.1.0 / Kotlin 2.4.0 / JDK 17 (aligned unit; wrapper
  generated in CI, jar not in repo)
- Release is debug-signed until the owner supplies signing secrets; do not
  publish as-is. R8 minify+shrink on release for size (target 1-3MB APK).
- No telemetry/remote code; outbound only cloudflare.com (+ api.cloudflare.com
  token verify) and user-configured dashboard host.
- MULTI_PROFILE unsupported devices fail closed (no shared-profile fallback).

Build: CI (.github/workflows/build-apk.yml) runs config parse gate, unit +
Robolectric tests, assembleDebug, apksigner verify, size report, artifact.
Local: `./gradlew :app:testDebugUnitTest :app:assembleDebug` (JDK 17).

图标：云形轮廓基于 thesvg.org 的 Cloudflare 图标（CC0-1.0，https://thesvg.org/icon/cloudflare）修改，配雾蓝渐变底与三色账号点。本应用为非官方应用，与 Cloudflare, Inc. 无关联。
