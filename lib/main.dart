import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'core/account_store.dart' as core;
import 'core/crypto_contract.dart';
import 'models.dart';
import 'native_bridge.dart';
import 'pages/account_list_page.dart';
import 'pages/dashboard_page.dart';
import 'pages/import_page.dart';
import 'pages/settings_page.dart';
import 'theme.dart';

/// CF Multi entry point. Zero pub dependencies beyond the Flutter SDK.
///
/// Wiring (slice C): UI stores are the persistent core-backed ones from
/// native_bridge.dart (encrypted KV over `cf-multi/native`), import
/// handlers are real (token verify+prefill / cookie profile import /
/// passphrase-encrypted metadata), and startup is fail-closed: if native
/// crypto is unavailable or stored data cannot be loaded, a fatal error
/// screen is shown instead of silently falling back to in-memory state.
/// If the device WebView lacks MULTI_PROFILE, the dashboard and cookie
/// import are blocked with an explicit message (never a shared profile);
/// token prefill still works.
void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const _BootstrapApp());
}

class _LoadedApp {
  const _LoadedApp({
    required this.accountStore,
    required this.settingsStore,
    required this.bridge,
    required this.handlers,
    required this.multiProfileSupported,
  });

  final PersistentAccountStore accountStore;
  final PersistentSettingsStore settingsStore;
  final NativeBridge bridge;
  final CfImportHandlers handlers;
  final bool multiProfileSupported;
}

Future<_LoadedApp> _loadApp() async {
  final bridge = NativeBridge();
  final kv = bridge.kvStore;
  if (!await kv.isCryptoAvailable()) {
    throw CryptoUnavailableException(
      '原生加密（Android Keystore）不可用，无法安全读取/保存账号数据。'
      '已停止启动，不会用明文或内存模式假装保存。',
    );
  }
  final accountStore = PersistentAccountStore(
    coreStore: core.AccountStore(kv: kv),
    kv: kv,
  );
  await accountStore.load();
  final settingsStore = PersistentSettingsStore(kv: kv);
  await settingsStore.load();
  final multiProfileSupported = await bridge.multiProfileSupported();
  return _LoadedApp(
    accountStore: accountStore,
    settingsStore: settingsStore,
    bridge: bridge,
    handlers: CfImportHandlers(bridge: bridge, store: accountStore),
    multiProfileSupported: multiProfileSupported,
  );
}

/// User-facing fatal message. Deliberately sanitized: raw exception text
/// can embed stored payload snippets, so only known-safe messages pass.
String _fatalMessage(Object error) => switch (error) {
  CryptoUnavailableException e => e.message,
  CryptoOperationException e => e.message,
  FormatException _ => '本地保存的数据损坏或无法解密。为避免覆盖原有数据，已停止启动且未清除任何内容。',
  PlatformException e => '原生层调用失败（${e.code}），已停止启动且未清除任何内容。',
  MissingPluginException _ =>
    '原生层（cf-multi/native）未注册，无法安全保存数据。已停止启动，不会用内存模式假装保存。',
  _ => '启动失败（${error.runtimeType}），已停止启动且未清除任何内容。',
};

class _BootstrapApp extends StatefulWidget {
  const _BootstrapApp();

  @override
  State<_BootstrapApp> createState() => _BootstrapAppState();
}

class _BootstrapAppState extends State<_BootstrapApp> {
  late Future<_LoadedApp> _future;

  @override
  void initState() {
    super.initState();
    _future = _loadApp();
  }

  void _retry() => setState(() => _future = _loadApp());

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<_LoadedApp>(
      future: _future,
      builder: (context, snapshot) {
        if (snapshot.hasError) {
          return _FatalApp(
            message: _fatalMessage(snapshot.error!),
            onRetry: _retry,
          );
        }
        final loaded = snapshot.data;
        if (loaded == null) {
          return const MaterialApp(
            debugShowCheckedModeBanner: false,
            home: Scaffold(body: Center(child: CircularProgressIndicator())),
          );
        }
        return CfMultiApp(loaded: loaded);
      },
    );
  }
}

/// Fail-closed startup screen: explains that nothing was loaded, wiped,
/// or silently kept in memory, and offers a retry.
class _FatalApp extends StatelessWidget {
  const _FatalApp({required this.message, required this.onRetry});

  final String message;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'CF Multi',
      debugShowCheckedModeBanner: false,
      theme: buildCfTheme(Brightness.light),
      darkTheme: buildCfTheme(Brightness.dark),
      locale: const Locale('zh', 'CN'),
      supportedLocales: const [Locale('zh', 'CN'), Locale('en')],
      localizationsDelegates: cfLocalizationsDelegates,
      home: Scaffold(
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(32),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Icon(Icons.lock_outline, size: 48),
                const SizedBox(height: 16),
                const Text(
                  '无法安全启动',
                  style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 8),
                Text(message, textAlign: TextAlign.center),
                const SizedBox(height: 20),
                FilledButton(onPressed: onRetry, child: const Text('重试')),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class CfMultiApp extends StatelessWidget {
  const CfMultiApp({super.key, required this.loaded});

  final _LoadedApp loaded;

  @override
  Widget build(BuildContext context) {
    final settingsStore = loaded.settingsStore;
    return AnimatedBuilder(
      animation: settingsStore,
      builder: (context, _) {
        final themeMode = switch (settingsStore.settings.themeModeIndex) {
          1 => ThemeMode.light,
          2 => ThemeMode.dark,
          _ => ThemeMode.system,
        };
        return MaterialApp(
          title: 'CF Multi',
          debugShowCheckedModeBanner: false,
          theme: buildCfTheme(Brightness.light),
          darkTheme: buildCfTheme(Brightness.dark),
          themeMode: themeMode,
          // Declare zh-CN so CJK glyphs resolve to Simplified forms on
          // non-Chinese system locales (same rule as dsh).
          locale: const Locale('zh', 'CN'),
          supportedLocales: const [Locale('zh', 'CN'), Locale('en')],
          localizationsDelegates: cfLocalizationsDelegates,
          home: _HomeShell(loaded: loaded),
        );
      },
    );
  }
}

class _HomeShell extends StatefulWidget {
  const _HomeShell({required this.loaded});

  final _LoadedApp loaded;

  @override
  State<_HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<_HomeShell> {
  int _tab = 0;

  void _openDashboard(Account account) {
    if (!widget.loaded.multiProfileSupported) {
      // Fail closed: without MULTI_PROFILE there is no per-account
      // isolation, so the dashboard must not open in a shared profile.
      showDialog<void>(
        context: context,
        builder: (dialogContext) => AlertDialog(
          title: const Text('设备 WebView 不支持账号隔离'),
          content: const Text(
            '当前 Android System WebView 不支持 MULTI_PROFILE，'
            '无法为每个账号提供隔离的登录空间。为避免账号串话，'
            '已阻止打开控制台，也不会导入 Cookie。\n\n'
            '请更新 Android System WebView 后重试；'
            '在此之前仍可使用「导入」页的 API Token 预填。',
          ),
          actions: [
            FilledButton(
              onPressed: () => Navigator.pop(dialogContext),
              child: const Text('知道了'),
            ),
          ],
        ),
      );
      return;
    }
    final settings = widget.loaded.settingsStore.settings;
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => DashboardPage(
          store: widget.loaded.accountStore,
          account: account,
          dashboardUrl: settings.dashboardUrl,
          userAgentOverride: settings.userAgentOverride,
          onClearAccountData: (account) =>
              widget.loaded.bridge.clearAccountData(account.id),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final loaded = widget.loaded;
    final pages = <Widget>[
      AccountListPage(
        store: loaded.accountStore,
        onOpenAccount: _openDashboard,
        // Wipe the isolated profile before the record is deleted; if the
        // native delete fails, the error propagates and the record stays.
        onDeleteAccountData: (account) =>
            loaded.bridge.deleteProfile(account.id),
      ),
      ImportPage(
        store: loaded.accountStore,
        onWebLogin: _openDashboard,
        onApplyToken: loaded.handlers.applyToken,
        onApplyCookies: loaded.handlers.applyCookies,
        onExportMetadata: loaded.handlers.exportMetadataEncrypted,
        onImportMetadata: loaded.handlers.importMetadataEncrypted,
      ),
      SettingsPage(
        settingsStore: loaded.settingsStore,
        onClearCache: () => loaded.bridge.clearCache(
          loaded.accountStore.accounts.map((a) => a.id).toList(),
        ),
      ),
    ];
    return Scaffold(
      body: IndexedStack(index: _tab, children: pages),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _tab,
        onDestinationSelected: (index) => setState(() => _tab = index),
        destinations: const [
          NavigationDestination(
            icon: Icon(Icons.people_outline),
            selectedIcon: Icon(Icons.people),
            label: '账号',
          ),
          NavigationDestination(
            icon: Icon(Icons.download_outlined),
            selectedIcon: Icon(Icons.download),
            label: '导入',
          ),
          NavigationDestination(
            icon: Icon(Icons.settings_outlined),
            selectedIcon: Icon(Icons.settings),
            label: '设置',
          ),
        ],
      ),
    );
  }
}
