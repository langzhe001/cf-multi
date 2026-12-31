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
  runApp(const CfMultiApp());
}

class LoadedApp {
  const LoadedApp({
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

Future<LoadedApp> _loadApp() async {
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
  return LoadedApp(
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

/// Loads everything the home shell needs. Injectable so widget tests can
/// drive the real root through loading -> loaded and loading -> error ->
/// retry without touching platform channels.
typedef AppLoader = Future<LoadedApp> Function();

/// App root. Per Flutter's official app structure there is exactly ONE
/// [MaterialApp] for the whole lifetime of the app, always in the same
/// slot of the tree with no changing key: loading, fatal-error and home
/// are just different `home` Scaffolds inside it.
///
/// v0.1.2-v0.1.5 swapped whole MaterialApps (loading app / fatal app /
/// main app) from a root FutureBuilder; the loading app had no theme,
/// locale or delegates, and swapping destroyed Navigator/focus state.
/// (The '_dependents.isEmpty' device red screens of v0.1.5/v0.1.6 were
/// NOT caused by this: they were autofocused dialog TextFields popping
/// without unfocus — see docs/postmortem-2026-12-31.md. Single root is
/// kept because it is the correct structure, not as that fix.)
class CfMultiApp extends StatefulWidget {
  const CfMultiApp({super.key, this.loader = _loadApp});

  final AppLoader loader;

  @override
  State<CfMultiApp> createState() => _CfMultiAppState();
}

class _CfMultiAppState extends State<CfMultiApp> {
  LoadedApp? _loaded;
  Object? _error;

  /// Theme mode lives above MaterialApp from the first frame (system
  /// until settings load), so MaterialApp itself never has to be
  /// re-created or re-parented when settings arrive or change.
  final ValueNotifier<ThemeMode> _themeMode = ValueNotifier<ThemeMode>(
    ThemeMode.system,
  );
  PersistentSettingsStore? _listenedSettings;

  @override
  void initState() {
    super.initState();
    _start();
  }

  @override
  void dispose() {
    _listenedSettings?.removeListener(_syncThemeMode);
    _themeMode.dispose();
    super.dispose();
  }

  int _loadGeneration = 0;

  Future<void> _start() async {
    final generation = ++_loadGeneration;
    try {
      final loaded = await widget.loader();
      // A newer retry superseded this load; drop the stale result
      // instead of leaking its store/bridge over the fresh one.
      if (!mounted || generation != _loadGeneration) return;
      _attachSettings(loaded.settingsStore);
      setState(() {
        _loaded = loaded;
        _error = null;
      });
    } catch (error) {
      if (!mounted || generation != _loadGeneration) return;
      setState(() => _error = error);
    }
  }

  void _retry() {
    setState(() {
      _loaded = null;
      _error = null;
    });
    _start();
  }

  void _attachSettings(PersistentSettingsStore store) {
    if (identical(_listenedSettings, store)) return;
    _listenedSettings?.removeListener(_syncThemeMode);
    _listenedSettings = store;
    store.addListener(_syncThemeMode);
    _syncThemeMode();
  }

  void _syncThemeMode() {
    final store = _listenedSettings;
    if (store == null) return;
    _themeMode.value = switch (store.settings.themeModeIndex) {
      1 => ThemeMode.light,
      2 => ThemeMode.dark,
      _ => ThemeMode.system,
    };
  }

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<ThemeMode>(
      valueListenable: _themeMode,
      builder: (context, themeMode, _) {
        return MaterialApp(
          title: 'CF Multi',
          debugShowCheckedModeBanner: false,
          theme: cfLightTheme,
          darkTheme: cfDarkTheme,
          themeMode: themeMode,
          // Declare zh-CN so CJK glyphs resolve to Simplified forms on
          // non-Chinese system locales (same rule as dsh). The delegates
          // are mandatory with a non-English locale: without them
          // MaterialLocalizations is missing and AppBar/TextField/
          // NavigationBar red-screen (v0.1.2 device bug).
          locale: const Locale('zh', 'CN'),
          supportedLocales: const [Locale('zh', 'CN'), Locale('en')],
          localizationsDelegates: cfLocalizationsDelegates,
          home: _buildHome(),
        );
      },
    );
  }

  Widget _buildHome() {
    final error = _error;
    if (error != null) {
      return _FatalPage(message: _fatalMessage(error), onRetry: _retry);
    }
    final loaded = _loaded;
    if (loaded == null) {
      return const Scaffold(
        body: Center(child: CircularProgressIndicator()),
      );
    }
    return _HomeShell(loaded: loaded);
  }
}

/// Fail-closed startup page (a Scaffold inside the one MaterialApp, not
/// its own app): explains that nothing was loaded, wiped, or silently
/// kept in memory, and offers a retry.
class _FatalPage extends StatelessWidget {
  const _FatalPage({required this.message, required this.onRetry});

  final String message;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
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
    );
  }
}

class _HomeShell extends StatefulWidget {
  const _HomeShell({required this.loaded});

  final LoadedApp loaded;

  @override
  State<_HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<_HomeShell> {
  int _tab = 0;
  bool _dashboardOpen = false;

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
    if (_dashboardOpen) return;
    _dashboardOpen = true;
    final settings = widget.loaded.settingsStore.settings;
    Navigator.of(context)
        .push(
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
        )
        .whenComplete(() => _dashboardOpen = false);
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
        isActive: _tab == 1,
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
        onDestinationSelected: (index) {
          // IndexedStack keeps hidden pages alive; a focused field on
          // the page being left would keep the keyboard up over the
          // next tab. Drop focus on every tab switch.
          FocusScope.of(context).unfocus();
          setState(() => _tab = index);
        },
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
