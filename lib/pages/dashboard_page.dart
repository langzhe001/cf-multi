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
/// Native -> Dart: onUrlChanged {accountId, url, canGoBack,
/// canGoForward}, onTitleChanged {accountId, title},
/// onLoginState {accountId, state}, onProgress {accountId, progress}.
/// Every event carries accountId and Dart drops events for any account
/// other than the one currently hosted: the channel is global (one
/// handler per channel name), so a disposed/previous account's late
/// callbacks must never write into the current account's UI.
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

  /// Live dashboard pages, topmost last. The method channel handler is
  /// a global singleton: without a stack, a second pushed page steals
  /// the first page's callbacks and its dispose leaves the first page
  /// deaf. Dispatch always goes to the topmost live page.
  static final List<_DashboardPageState> _livePages = [];

  late Account _account;
  late final TextEditingController _addressController;
  late final FocusNode _addressFocusNode;

  /// URL handed to the platform view at creation time only.
  /// creationParams are consumed once when the view is created; feeding
  /// the live [_currentUrl] there rebuilds with params that are silently
  /// ignored and misleads maintainers into thinking params navigate.
  String _initialUrl = '';
  String _currentUrl = '';
  String _title = '';

  /// Progress is high-frequency: a ValueNotifier + ValueListenableBuilder
  /// around just the progress bar keeps it from rebuilding the whole
  /// Scaffold (official Flutter performance guidance: narrow rebuilds).
  final ValueNotifier<double?> _progress = ValueNotifier<double?>(null);
  bool _canGoBack = false;
  bool _canGoForward = false;

  /// True once onPlatformViewCreated fires for the current account's
  /// view. View commands before that would hit a stale/absent view.
  bool _viewReady = false;

  bool get _hasNativeWebView =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  @override
  void initState() {
    super.initState();
    _account = widget.account;
    _initialUrl = widget.dashboardUrl;
    _currentUrl = widget.dashboardUrl;
    _addressController = TextEditingController(text: _currentUrl);
    _addressFocusNode = FocusNode();
    _lastWidgetAccountId = widget.account.id;
    _livePages.add(this);
    _channel.setMethodCallHandler(_dispatchNativeCall);
  }

  static Future<dynamic> _dispatchNativeCall(MethodCall call) async {
    if (_livePages.isEmpty) return null;
    return _livePages.last._onNativeCall(call);
  }

  /// Account id the PARENT last handed us. Comparing widget.account
  /// against _account would misread an in-page switch as a parent
  /// change and switch back on the next parent rebuild.
  late String _lastWidgetAccountId;

  @override
  void didUpdateWidget(DashboardPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.account.id != _lastWidgetAccountId) {
      _lastWidgetAccountId = widget.account.id;
      // No setState here: didUpdateWidget runs right before build, so
      // mutating fields directly is the official pattern.
      _applySwitch(widget.account);
    } else if (widget.account.id == _account.id) {
      // Same account: sync the snapshot (name/login state may have
      // changed in the store) without resetting navigation.
      _account = widget.account;
    }
  }

  @override
  void dispose() {
    _livePages.remove(this);
    if (_livePages.isEmpty) {
      _channel.setMethodCallHandler(null);
    }
    _addressController.dispose();
    _addressFocusNode.dispose();
    _progress.dispose();
    super.dispose();
  }

  void _switchTo(Account account) {
    setState(() => _applySwitch(account));
  }

  void _applySwitch(Account account) {
    _account = account;
    _initialUrl = widget.dashboardUrl;
    _currentUrl = widget.dashboardUrl;
    _addressController.text = _currentUrl;
    _title = '';
    _progress.value = null;
    _canGoBack = false;
    _canGoForward = false;
    _viewReady = false;
  }

  Future<dynamic> _onNativeCall(MethodCall call) async {
    final raw = call.arguments;
    final args = <String, Object?>{
      if (raw is Map)
        for (final entry in raw.entries)
          if (entry.key is String) entry.key as String: entry.value,
    };
    // Drop late callbacks from a previous account's view: the channel
    // handler is global, so without this guard they would overwrite the
    // current account's address bar, title and login state.
    if (args['accountId'] != _account.id) return null;
    switch (call.method) {
      case 'onUrlChanged':
        final url = args['url'];
        if (!mounted || url is! String) return null;
        setState(() {
          _currentUrl = url;
          final back = args['canGoBack'];
          if (back is bool) _canGoBack = back;
          final forward = args['canGoForward'];
          if (forward is bool) _canGoForward = forward;
        });
        // Never stomp text the user is typing: assigning .text resets
        // selection/composing. Only mirror navigation when unfocused.
        if (!_addressFocusNode.hasFocus && _addressController.text != url) {
          _addressController.text = url;
        }
      case 'onTitleChanged':
        final title = args['title'];
        if (!mounted || title is! String) return null;
        setState(() => _title = title);
      case 'onProgress':
        final value = args['progress'];
        if (!mounted || value is! num) return null;
        final progress = value.toDouble();
        if (!progress.isFinite) return null;
        _progress.value = progress >= 1 ? null : progress.clamp(0, 1);
      case 'onLoginState':
        final targetId = _account.id;
        final state = LoginStateLabel.fromName(
          args['state'] is String ? args['state'] as String : null,
        );
        try {
          await widget.store.setLoginState(targetId, state);
        } catch (_) {
          // Persistence failure must not escape as an uncaught async
          // error back through the channel; the next page load retries.
          return null;
        }
        final refreshed = widget.store.byId(targetId);
        if (mounted && refreshed != null && _account.id == targetId) {
          setState(() => _account = refreshed);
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
    if (!_viewReady && method != 'clearAccountData') {
      _notice('WebView 尚未就绪，请稍候再试');
      return false;
    }
    try {
      await _channel
          .invokeMethod<void>(method, args)
          .timeout(const Duration(seconds: 15));
      return true;
    } on MissingPluginException {
      _notice('原生 WebView 尚未注册（$kWebViewType），操作未执行');
      return false;
    } on PlatformException catch (error) {
      _notice('操作失败：${error.message ?? error.code}');
      return false;
    } catch (error) {
      _notice('操作失败：$error');
      return false;
    }
  }

  void _notice(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message)));
  }

  Future<void> _copyCurrentUrl() async {
    try {
      await Clipboard.setData(ClipboardData(text: _currentUrl));
      _notice('已复制当前地址');
    } catch (error) {
      _notice('复制失败：$error');
    }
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
    return PopScope(
      // System back walks the WebView history before leaving the page.
      canPop: !_canGoBack,
      onPopInvokedWithResult: (didPop, result) {
        if (!didPop && _canGoBack) {
          _invoke('goBack', {'accountId': _account.id});
        }
      },
      child: CfBackdrop(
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
                    _copyCurrentUrl();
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
                      focusNode: _addressFocusNode,
                      keyboardType: TextInputType.url,
                      textInputAction: TextInputAction.go,
                      autocorrect: false,
                      enableSuggestions: false,
                      smartDashesType: SmartDashesType.disabled,
                      smartQuotesType: SmartQuotesType.disabled,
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
            ValueListenableBuilder<double?>(
              valueListenable: _progress,
              builder: (context, progress, _) => progress == null
                  ? const SizedBox(height: 2)
                  : LinearProgressIndicator(
                      value: progress,
                      minHeight: 2,
                      backgroundColor: Colors.transparent,
                    ),
            ),
            Expanded(child: _webViewHost(context)),
          ],
        ),
        ),
      ),
    );
  }

  Widget _webViewHost(BuildContext context) {
    if (!_hasNativeWebView) {
      final theme = Theme.of(context);
      return Center(
        child: SingleChildScrollView(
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
                maxLines: 4,
                overflow: TextOverflow.ellipsis,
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
    final hostedId = _account.id;
    return AndroidView(
      key: ValueKey('webview-$hostedId'),
      viewType: kWebViewType,
      creationParams: <String, Object?>{
        'accountId': hostedId,
        'url': _initialUrl,
        'userAgent': widget.userAgentOverride,
      },
      creationParamsCodec: const StandardMessageCodec(),
      onPlatformViewCreated: (_) {
        // A previous account's view may report created late; only the
        // currently hosted account's view counts as ready.
        if (mounted && _account.id == hostedId) {
          setState(() => _viewReady = true);
        }
      },
    );
  }

  Future<void> _showSwitcher() async {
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
              child: ListenableBuilder(
                listenable: widget.store,
                builder: (context, _) {
                  final accounts = widget.store.accounts;
                  return ListView.builder(
                    shrinkWrap: true,
                    itemCount: accounts.length,
                    itemBuilder: (context, index) {
                      final account = accounts[index];
                      final isCurrent = account.id == _account.id;
                      return ListTile(
                        leading: AccountAvatar(account: account, size: 36),
                        title: Text(
                          account.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                        subtitle: Text(
                          (account.emailHint?.trim().isNotEmpty ?? false)
                              ? account.emailHint!
                              : account.loginState.label,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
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
    try {
      await widget.store.setActive(picked.id);
    } catch (error) {
      _notice('切换失败：$error');
      return;
    }
    if (!mounted) return;
    // Re-read from the store: `picked` is a snapshot from when the sheet
    // was built and may carry a stale login state.
    _switchTo(widget.store.byId(picked.id) ?? picked);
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
    // Snapshot the target: every step below must act on THIS account
    // even if the hosted account changes while awaiting.
    final target = _account;
    var cleared = false;
    if (widget.onClearAccountData != null) {
      try {
        await widget.onClearAccountData!(target);
        cleared = true;
      } catch (error) {
        _notice('清除失败：$error');
        cleared = false;
      }
    } else {
      cleared = await _invoke('clearAccountData', {'accountId': target.id});
    }
    if (!cleared) return;
    try {
      await widget.store.setLoginState(target.id, LoginState.loggedOut);
    } catch (error) {
      _notice('数据已清除，但登录状态保存失败：$error');
      return;
    }
    final refreshed = widget.store.byId(target.id);
    if (!mounted) return;
    if (refreshed != null && _account.id == target.id) {
      setState(() => _account = refreshed);
    }
    _notice('已清除账号数据：${target.name}');
  }
}
