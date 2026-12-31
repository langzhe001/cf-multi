import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../models.dart';
import '../store.dart';
import '../theme.dart';

/// Platform-view type registered by the native slice. Creation params:
/// {accountId, url, userAgent}. The native side must isolate cookies /
/// storage per accountId (separate WebView profile or data directory).
const String kWebViewType = 'cf-multi/webview';

/// Method channel for the currently hosted WebView.
/// Dart -> native: goBack, goForward, reload, loadUrl {url},
/// clearAccountData {accountId}.
/// Native -> Dart: onUrlChanged {url}, onTitleChanged {title},
/// onLoginState {accountId, state}, onProgress {progress 0..1}.
const String kWebViewChannel = 'cf-multi/webview';

/// Dashboard host: address bar, back/forward/refresh, account switcher
/// sheet, clear-account-data. The WebView itself is a platform view;
/// on platforms without the native registration a placeholder is shown
/// so the UI stays runnable.
class DashboardPage extends StatefulWidget {
  const DashboardPage({
    super.key,
    required this.store,
    required this.account,
    required this.dashboardUrl,
    this.userAgentOverride = '',
    this.onClearAccountData,
  });

  final AccountStore store;
  final Account account;
  final String dashboardUrl;
  final String userAgentOverride;

  /// Optional override for clearing data; defaults to the method channel.
  final Future<void> Function(Account account)? onClearAccountData;

  @override
  State<DashboardPage> createState() => _DashboardPageState();
}

class _DashboardPageState extends State<DashboardPage> {
  static const _channel = MethodChannel(kWebViewChannel);

  late Account _account;
  late final TextEditingController _addressController;
  String _currentUrl = '';
  String _title = '';
  double? _progress;
  bool _canGoBack = false;
  bool _canGoForward = false;

  bool get _hasNativeWebView =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  @override
  void initState() {
    super.initState();
    _account = widget.account;
    _currentUrl = widget.dashboardUrl;
    _addressController = TextEditingController(text: _currentUrl);
    _channel.setMethodCallHandler(_onNativeCall);
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    _addressController.dispose();
    super.dispose();
  }

  Future<dynamic> _onNativeCall(MethodCall call) async {
    final args = (call.arguments as Map?)?.cast<String, Object?>() ?? {};
    switch (call.method) {
      case 'onUrlChanged':
        final url = args['url'] as String? ?? '';
        if (!mounted) return null;
        setState(() {
          _currentUrl = url;
          _canGoBack = args['canGoBack'] as bool? ?? _canGoBack;
          _canGoForward = args['canGoForward'] as bool? ?? _canGoForward;
          if (_addressController.text != url) {
            _addressController.text = url;
          }
        });
      case 'onTitleChanged':
        if (!mounted) return null;
        setState(() => _title = args['title'] as String? ?? '');
      case 'onProgress':
        final value = (args['progress'] as num?)?.toDouble();
        if (!mounted) return null;
        setState(
          () => _progress = (value == null || value >= 1)
              ? null
              : value.clamp(0, 1),
        );
      case 'onLoginState':
        final id = args['accountId'] as String?;
        final state = LoginStateLabel.fromName(args['state'] as String?);
        if (id != null) {
          await widget.store.setLoginState(id, state);
          final refreshed = widget.store.byId(_account.id);
          if (mounted && refreshed != null) {
            setState(() => _account = refreshed);
          }
        }
    }
    return null;
  }

  /// Returns true only when the native call actually succeeded, so
  /// callers never report success (or change login state) on failure.
  Future<bool> _invoke(String method, [Map<String, Object?>? args]) async {
    if (!_hasNativeWebView) {
      _notice('当前平台尚未接入原生 WebView，操作未执行');
      return false;
    }
    try {
      await _channel.invokeMethod<void>(method, args);
      return true;
    } on MissingPluginException {
      _notice('原生 WebView 尚未注册（$kWebViewType），操作未执行');
      return false;
    } on PlatformException catch (error) {
      _notice('操作失败：${error.message ?? error.code}');
      return false;
    }
  }

  void _notice(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(message)));
  }

  void _submitAddress(String raw) {
    var url = raw.trim();
    if (url.isEmpty) return;
    if (!url.contains('://')) url = 'https://$url';
    final uri = Uri.tryParse(url);
    if (uri == null || uri.host.isEmpty) {
      _notice('地址格式不正确');
      return;
    }
    setState(() => _currentUrl = url);
    _invoke('loadUrl', {'accountId': _account.id, 'url': url});
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return CfBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          titleSpacing: 0,
          title: Row(
            children: [
              AccountAvatar(account: _account, size: 32),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      _account.name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: theme.textTheme.titleSmall,
                    ),
                    Text(
                      _title.isEmpty ? _account.loginState.label : _title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: theme.textTheme.bodySmall,
                    ),
                  ],
                ),
              ),
            ],
          ),
          actions: [
            IconButton(
              tooltip: '切换账号',
              icon: const Icon(Icons.swap_horiz),
              onPressed: _showSwitcher,
            ),
            PopupMenuButton<String>(
              tooltip: '更多操作',
              onSelected: (value) {
                switch (value) {
                  case 'home':
                    _submitAddress(widget.dashboardUrl);
                  case 'copyUrl':
                    Clipboard.setData(ClipboardData(text: _currentUrl));
                    _notice('已复制当前地址');
                  case 'clearData':
                    _confirmClearData();
                }
              },
              itemBuilder: (context) => const [
                PopupMenuItem(
                  value: 'home',
                  child: ListTile(
                    leading: Icon(Icons.home_outlined),
                    title: Text('回到控制台首页'),
                    contentPadding: EdgeInsets.zero,
                  ),
                ),
                PopupMenuItem(
                  value: 'copyUrl',
                  child: ListTile(
                    leading: Icon(Icons.link),
                    title: Text('复制当前地址'),
                    contentPadding: EdgeInsets.zero,
                  ),
                ),
                PopupMenuItem(
                  value: 'clearData',
                  child: ListTile(
                    leading: Icon(Icons.delete_sweep_outlined),
                    title: Text('清除此账号数据'),
                    contentPadding: EdgeInsets.zero,
                  ),
                ),
              ],
            ),
          ],
        ),
        body: Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(8, 0, 8, 8),
              child: Row(
                children: [
                  IconButton(
                    tooltip: '后退',
                    icon: const Icon(Icons.arrow_back),
                    onPressed: _canGoBack
                        ? () => _invoke('goBack', {'accountId': _account.id})
                        : null,
                  ),
                  IconButton(
                    tooltip: '前进',
                    icon: const Icon(Icons.arrow_forward),
                    onPressed: _canGoForward
                        ? () => _invoke('goForward', {'accountId': _account.id})
                        : null,
                  ),
                  IconButton(
                    tooltip: '刷新',
                    icon: const Icon(Icons.refresh),
                    onPressed: () =>
                        _invoke('reload', {'accountId': _account.id}),
                  ),
                  Expanded(
                    child: TextField(
                      controller: _addressController,
                      keyboardType: TextInputType.url,
                      textInputAction: TextInputAction.go,
                      autocorrect: false,
                      enableSuggestions: false,
                      style: const TextStyle(fontSize: 14),
                      decoration: const InputDecoration(
                        hintText: '输入地址',
                        prefixIcon: Icon(Icons.lock_outline, size: 16),
                        isDense: true,
                        contentPadding: EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 10,
                        ),
                      ),
                      onSubmitted: _submitAddress,
                    ),
                  ),
                ],
              ),
            ),
            if (_progress != null)
              LinearProgressIndicator(
                value: _progress,
                minHeight: 2,
                backgroundColor: Colors.transparent,
              ),
            Expanded(child: _webViewHost(context)),
          ],
        ),
      ),
    );
  }

  Widget _webViewHost(BuildContext context) {
    if (!_hasNativeWebView) {
      final theme = Theme.of(context);
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const CfIconDisc(Icons.web_asset_outlined, tint: 7),
              const SizedBox(height: 16),
              Text('WebView 宿主占位', style: theme.textTheme.titleMedium),
              const SizedBox(height: 6),
              Text(
                '原生层注册 PlatformView「$kWebViewType」后，\n'
                '这里将按账号隔离加载：\n$_currentUrl',
                textAlign: TextAlign.center,
                style: theme.textTheme.bodySmall,
              ),
              const SizedBox(height: 12),
              LoginStateChip(state: _account.loginState),
            ],
          ),
        ),
      );
    }
    // Keyed by account id so switching accounts recreates the platform
    // view with the other account's isolated profile.
    return AndroidView(
      key: ValueKey('webview-${_account.id}'),
      viewType: kWebViewType,
      creationParams: <String, Object?>{
        'accountId': _account.id,
        'url': _currentUrl,
        'userAgent': widget.userAgentOverride,
      },
      creationParamsCodec: const StandardMessageCodec(),
    );
  }

  Future<void> _showSwitcher() async {
    final accounts = widget.store.accounts;
    final picked = await showModalBottomSheet<Account>(
      context: context,
      builder: (sheetContext) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
              child: Text(
                '切换账号',
                style: Theme.of(sheetContext).textTheme.titleMedium,
              ),
            ),
            Flexible(
              child: ListView.builder(
                shrinkWrap: true,
                itemCount: accounts.length,
                itemBuilder: (context, index) {
                  final account = accounts[index];
                  final isCurrent = account.id == _account.id;
                  return ListTile(
                    leading: AccountAvatar(account: account, size: 36),
                    title: Text(account.name),
                    subtitle: Text(
                      account.emailHint ?? account.loginState.label,
                    ),
                    trailing: isCurrent
                        ? Icon(
                            Icons.check_circle,
                            color: Theme.of(context).colorScheme.primary,
                          )
                        : LoginStateChip(state: account.loginState),
                    onTap: () => Navigator.pop(sheetContext, account),
                  );
                },
              ),
            ),
            const SizedBox(height: 8),
          ],
        ),
      ),
    );
    if (picked == null || picked.id == _account.id || !mounted) return;
    await widget.store.setActive(picked.id);
    if (!mounted) return;
    setState(() {
      _account = picked;
      _currentUrl = widget.dashboardUrl;
      _addressController.text = _currentUrl;
      _title = '';
      _canGoBack = false;
      _canGoForward = false;
    });
    _notice('已切换到账号：${picked.name}');
  }

  Future<void> _confirmClearData() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('清除此账号数据'),
        content: Text(
          '将清除「${_account.name}」在本机保存的 Cookie、缓存与网页存储，登录状态会变为未登录。账号记录本身保留。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialogContext, false),
            child: const Text('取消'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(dialogContext).colorScheme.error,
              foregroundColor: Theme.of(dialogContext).colorScheme.onError,
            ),
            onPressed: () => Navigator.pop(dialogContext, true),
            child: const Text('清除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    var cleared = false;
    if (widget.onClearAccountData != null) {
      try {
        await widget.onClearAccountData!(_account);
        cleared = true;
      } catch (error) {
        _notice('清除失败：$error');
        cleared = false;
      }
    } else {
      cleared = await _invoke('clearAccountData', {'accountId': _account.id});
    }
    if (!cleared) return;
    await widget.store.setLoginState(_account.id, LoginState.loggedOut);
    final refreshed = widget.store.byId(_account.id);
    if (!mounted) return;
    if (refreshed != null) setState(() => _account = refreshed);
    _notice('已清除账号数据：${_account.name}');
  }
}
