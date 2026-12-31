import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../models.dart';
import '../store.dart';
import '../theme.dart';

/// Cookie paste formats the import route understands.
enum CookieFormat {
  auto('自动识别'),
  json('JSON'),
  netscape('Netscape'),
  header('Header');

  const CookieFormat(this.label);
  final String label;
}

/// Best-effort format sniffing for pasted cookies. Pure and testable:
/// JSON array/object, Netscape tab-separated lines, otherwise a
/// `name=value; name2=value2` Cookie header.
CookieFormat detectCookieFormat(String raw) {
  final text = raw.trim();
  if (text.isEmpty) return CookieFormat.auto;
  if (text.startsWith('[') || text.startsWith('{')) {
    try {
      jsonDecode(text);
      return CookieFormat.json;
    } on FormatException {
      // Fall through to the other shapes.
    }
  }
  for (final line in text.split('\n')) {
    final trimmed = line.trim();
    // '#HttpOnly_' prefixed lines are Netscape data rows, not comments.
    if (trimmed.isEmpty ||
        (trimmed.startsWith('#') && !trimmed.startsWith('#HttpOnly_'))) {
      continue;
    }
    if (trimmed.split('\t').length >= 7) return CookieFormat.netscape;
    break;
  }
  if (text.contains('=')) return CookieFormat.header;
  return CookieFormat.auto;
}

typedef WebLoginHandler = void Function(Account account);
typedef TokenHandler = Future<void> Function(Account account, String token);
typedef CookieHandler = Future<void> Function(
  Account account,
  String raw,
  CookieFormat format,
);
typedef MetadataExportHandler = Future<String?> Function(String passphrase);
typedef MetadataImportHandler = Future<void> Function(
  String payload,
  String passphrase,
);

/// Import routes: WebView 登录 / API Token 预填 / Cookie 导入 /
/// 元数据导入导出（加密口令）。Handlers are injected by the native /
/// persistence slices; without one the route explains it is not wired yet
/// instead of pretending to succeed. Secrets typed here are never stored
/// in widget state beyond the text controllers and are cleared on submit.
class ImportPage extends StatefulWidget {
  const ImportPage({
    super.key,
    required this.store,
    this.isActive = true,
    this.onWebLogin,
    this.onApplyToken,
    this.onApplyCookies,
    this.onExportMetadata,
    this.onImportMetadata,
  });

  final AccountStore store;

  /// False when another tab is showing (IndexedStack keeps this page
  /// alive). Leaving the tab clears secret inputs: they must not sit
  /// in a hidden page indefinitely.
  final bool isActive;
  final WebLoginHandler? onWebLogin;
  final TokenHandler? onApplyToken;
  final CookieHandler? onApplyCookies;
  final MetadataExportHandler? onExportMetadata;
  final MetadataImportHandler? onImportMetadata;

  @override
  State<ImportPage> createState() => _ImportPageState();
}

class _ImportPageState extends State<ImportPage> {
  String? _selectedAccountId;
  int _openRoute = 0;

  final _tokenController = TextEditingController();
  final _cookieController = TextEditingController();
  final _exportPassController = TextEditingController();
  final _importPassController = TextEditingController();
  final _metadataController = TextEditingController();
  CookieFormat _cookieFormat = CookieFormat.auto;

  /// Cached detection result, recomputed on edit/paste only — build must
  /// not jsonDecode the whole pasted payload on every rebuild/keystroke.
  CookieFormat? _detectedFormat;
  bool _showToken = false;
  bool _busy = false;
  Timer? _detectDebounce;
  bool _fallbackNoticeShown = false;

  @override
  void didUpdateWidget(ImportPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.isActive && !widget.isActive) {
      _clearSecrets();
    }
  }

  void _clearSecrets() {
    _tokenController.clear();
    _cookieController.clear();
    _exportPassController.clear();
    _importPassController.clear();
    _showToken = false;
    _detectedFormat = null;
  }

  @override
  void dispose() {
    _detectDebounce?.cancel();
    _tokenController.dispose();
    _cookieController.dispose();
    _exportPassController.dispose();
    _importPassController.dispose();
    _metadataController.dispose();
    super.dispose();
  }

  Account? _selectedAccount(List<Account> accounts) {
    if (accounts.isEmpty) return null;
    for (final account in accounts) {
      if (account.id == _selectedAccountId) return account;
    }
    final activeId = widget.store.activeAccountId;
    for (final account in accounts) {
      if (account.id == activeId) return account;
    }
    return accounts.first;
  }

  void _notice(String message) {
    if (!mounted) return;
    showCfSnackBar(context, message);
  }

  Future<void> _run(Future<void> Function() action) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await action();
    } catch (error) {
      _notice('操作失败：$error');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.store,
      builder: (context, _) {
        final accounts = widget.store.accounts;
        final selected = _selectedAccount(accounts);
        // If the previously selected account was deleted, selection
        // silently falls back — importing into the wrong account's
        // isolated space is exactly what must not happen quietly.
        if (_selectedAccountId != null &&
            accounts.every((a) => a.id != _selectedAccountId) &&
            selected != null &&
            !_fallbackNoticeShown) {
          _fallbackNoticeShown = true;
          final fallbackName = selected.name;
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (!mounted) return;
            setState(() => _selectedAccountId = null);
            _notice('原目标账号已被删除，已切换为「$fallbackName」，请确认后再导入');
          });
        }
        return CfBackdrop(
          child: Scaffold(
            backgroundColor: Colors.transparent,
            appBar: AppBar(title: const Text('导入')),
            body: ListView(
              padding: const EdgeInsets.only(bottom: 32),
              children: [
                const CfSectionHeader(
                  '目标账号',
                  subtitle: '下面的登录方式都会写入所选账号的隔离空间。',
                ),
                Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: CfTokens.gutter,
                  ),
                  child: accounts.isEmpty
                      ? Card(
                          child: ListTile(
                            leading: const CfIconDisc(
                              Icons.person_add_alt_outlined,
                              tint: 1,
                            ),
                            title: const Text('还没有账号'),
                            subtitle: const Text('先在「账号」页添加一个账号，再回来导入。'),
                          ),
                        )
                      : Card(
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 16,
                              vertical: 8,
                            ),
                            child: DropdownButtonHideUnderline(
                              child: DropdownButton<String>(
                                isExpanded: true,
                                value: selected?.id,
                                items: [
                                  for (final account in accounts)
                                    DropdownMenuItem(
                                      value: account.id,
                                      child: Row(
                                        children: [
                                          AccountAvatar(
                                            account: account,
                                            size: 28,
                                          ),
                                          const SizedBox(width: 10),
                                          Expanded(
                                            child: Text(
                                              account.name,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                            ),
                                          ),
                                          LoginStateChip(
                                            state: account.loginState,
                                          ),
                                        ],
                                      ),
                                    ),
                                ],
                                onChanged: (id) => setState(() {
                                      _selectedAccountId = id;
                                      _fallbackNoticeShown = false;
                                    }),
                              ),
                            ),
                          ),
                        ),
                ),
                const CfSectionHeader('登录方式'),
                _routeCard(
                  context,
                  index: 0,
                  icon: Icons.open_in_browser,
                  tint: 0,
                  title: 'WebView 登录',
                  subtitle: '在隔离的内置浏览器里登录 Cloudflare 控制台',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        '推荐方式。登录状态只保存在该账号自己的空间里，与其他账号互不影响；遇到验证时按页面提示完成即可。',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 12),
                      FilledButton.icon(
                        onPressed: selected == null || _busy
                            ? null
                            : () {
                                if (widget.onWebLogin == null) {
                                  _notice('WebView 登录尚未接入原生层');
                                  return;
                                }
                                try {
                                  widget.onWebLogin!(selected);
                                } catch (error) {
                                  _notice('打开失败：$error');
                                }
                              },
                        icon: const Icon(Icons.login),
                        label: const Text('打开控制台登录'),
                      ),
                    ],
                  ),
                ),
                _routeCard(
                  context,
                  index: 1,
                  icon: Icons.key_outlined,
                  tint: 4,
                  title: 'API Token 预填',
                  subtitle: '验证 Token 并预填邮箱 / Account ID，不保存 Token、不等于登录',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      TextField(
                        controller: _tokenController,
                        enabled: !_busy,
                        obscureText: !_showToken,
                        autocorrect: false,
                        enableSuggestions: false,
                        smartDashesType: SmartDashesType.disabled,
                        smartQuotesType: SmartQuotesType.disabled,
                        enableIMEPersonalizedLearning: false,
                        decoration: InputDecoration(
                          labelText: 'API Token',
                          hintText: '粘贴 Token，不要带 Bearer 前缀',
                          suffixIcon: IconButton(
                            tooltip: _showToken ? '隐藏' : '显示',
                            icon: Icon(
                              _showToken
                                  ? Icons.visibility_off_outlined
                                  : Icons.visibility_outlined,
                            ),
                            onPressed: () =>
                                setState(() => _showToken = !_showToken),
                          ),
                        ),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        'Token 只在内存中用于本次验证，验证后立即清除，不落盘、不等于 Dashboard 登录；登录仍需 WebView 登录或 Cookie 导入。请使用权限最小的 Token。',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 12),
                      FilledButton.icon(
                        onPressed: selected == null || _busy
                            ? null
                            : () => _submitToken(selected),
                        icon: const Icon(Icons.verified_outlined),
                        label: const Text('验证并预填'),
                      ),
                    ],
                  ),
                ),
                _routeCard(
                  context,
                  index: 2,
                  icon: Icons.cookie_outlined,
                  tint: 5,
                  title: 'Cookie 导入',
                  subtitle: '粘贴 JSON / Netscape / Header 格式的 Cookie',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      SegmentedButton<CookieFormat>(
                        segments: [
                          for (final format in CookieFormat.values)
                            ButtonSegment(
                              value: format,
                              label: Text(
                                format.label,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                        ],
                        selected: {_cookieFormat},
                        onSelectionChanged: (selection) =>
                            setState(() => _cookieFormat = selection.first),
                      ),
                      const SizedBox(height: 12),
                      TextField(
                        controller: _cookieController,
                        enabled: !_busy,
                        minLines: 4,
                        maxLines: 8,
                        autocorrect: false,
                        enableSuggestions: false,
                        smartDashesType: SmartDashesType.disabled,
                        smartQuotesType: SmartQuotesType.disabled,
                        enableIMEPersonalizedLearning: false,
                        style: const TextStyle(
                          fontSize: 13,
                          fontFamily: 'monospace',
                        ),
                        decoration: const InputDecoration(
                          labelText: 'Cookie 内容',
                          hintText: 'JSON 数组、Netscape 导出文本，或 name=value; ...',
                          alignLabelWithHint: true,
                        ),
                        onChanged: (value) {
                          // Debounce: detection jsonDecodes the whole
                          // paste; per-keystroke on a large export janks.
                          _detectDebounce?.cancel();
                          if (value.trim().isEmpty) {
                            setState(() => _detectedFormat = null);
                            return;
                          }
                          _detectDebounce = Timer(
                            const Duration(milliseconds: 300),
                            () {
                              if (mounted) {
                                setState(
                                  () => _detectedFormat =
                                      detectCookieFormat(value),
                                );
                              }
                            },
                          );
                        },
                      ),
                      const SizedBox(height: 8),
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              _detectedFormat == null
                                  ? '支持浏览器扩展导出的三种常见格式。'
                                  : '识别为：${_detectedFormat!.label}',
                              style: Theme.of(context).textTheme.bodySmall,
                            ),
                          ),
                          TextButton.icon(
                            onPressed: _busy ? null : _pasteCookies,
                            icon: const Icon(Icons.content_paste, size: 16),
                            label: const Text('从剪贴板粘贴'),
                          ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      FilledButton.icon(
                        onPressed: selected == null || _busy
                            ? null
                            : () => _submitCookies(selected),
                        icon: const Icon(Icons.download_outlined),
                        label: const Text('导入 Cookie'),
                      ),
                    ],
                  ),
                ),
                _routeCard(
                  context,
                  index: 3,
                  icon: Icons.lock_outline,
                  tint: 2,
                  title: '元数据导入 / 导出',
                  subtitle: '账号清单加密备份，口令保护，不含登录凭据',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        '导出内容只有账号名称、颜色、邮箱提示与 Account ID，不包含 Cookie、Token 或密码。文件用你设置的口令加密。',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 12),
                      TextField(
                        controller: _exportPassController,
                        enabled: !_busy,
                        obscureText: true,
                        autocorrect: false,
                        enableSuggestions: false,
                        smartDashesType: SmartDashesType.disabled,
                        smartQuotesType: SmartQuotesType.disabled,
                        enableIMEPersonalizedLearning: false,
                        decoration: const InputDecoration(
                          labelText: '导出口令',
                          hintText: '至少 12 位，请自行妥善保管',
                        ),
                      ),
                      const SizedBox(height: 12),
                      OutlinedButton.icon(
                        onPressed: _busy ? null : _exportMetadata,
                        icon: const Icon(Icons.upload_outlined),
                        label: const Text('加密导出并复制'),
                      ),
                      const SizedBox(height: 20),
                      TextField(
                        controller: _metadataController,
                        enabled: !_busy,
                        minLines: 3,
                        maxLines: 6,
                        autocorrect: false,
                        enableSuggestions: false,
                        smartDashesType: SmartDashesType.disabled,
                        smartQuotesType: SmartQuotesType.disabled,
                        enableIMEPersonalizedLearning: false,
                        style: const TextStyle(
                          fontSize: 13,
                          fontFamily: 'monospace',
                        ),
                        decoration: const InputDecoration(
                          labelText: '待导入的元数据',
                          hintText: '粘贴之前导出的加密文本',
                          alignLabelWithHint: true,
                        ),
                      ),
                      const SizedBox(height: 12),
                      TextField(
                        controller: _importPassController,
                        enabled: !_busy,
                        obscureText: true,
                        autocorrect: false,
                        enableSuggestions: false,
                        smartDashesType: SmartDashesType.disabled,
                        smartQuotesType: SmartQuotesType.disabled,
                        enableIMEPersonalizedLearning: false,
                        decoration: const InputDecoration(
                          labelText: '导入口令',
                          hintText: '导出时设置的口令',
                        ),
                      ),
                      const SizedBox(height: 12),
                      FilledButton.icon(
                        onPressed: _busy ? null : _importMetadata,
                        icon: const Icon(Icons.download_outlined),
                        label: const Text('解密并导入'),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _routeCard(
    BuildContext context, {
    required int index,
    required IconData icon,
    required int tint,
    required String title,
    required String subtitle,
    required Widget child,
  }) {
    final open = _openRoute == index;
    return Padding(
      padding: const EdgeInsets.fromLTRB(
        CfTokens.gutter,
        0,
        CfTokens.gutter,
        10,
      ),
      child: Card(
        child: Column(
          children: [
            ListTile(
              leading: CfIconDisc(icon, tint: tint),
              title: Text(title),
              subtitle: Text(subtitle),
              trailing: Icon(open ? Icons.expand_less : Icons.expand_more),
              onTap: () {
                // Collapsing unmounts the focused field's subtree;
                // drop focus first (same teardown class as the
                // dialog '_dependents.isEmpty' device red screen).
                FocusScope.of(context).unfocus();
                if (open || index != 1) _showToken = false;
                setState(() => _openRoute = open ? -1 : index);
              },
            ),
            if (open)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
                child: child,
              ),
          ],
        ),
      ),
    );
  }

  Future<void> _submitToken(Account account) async {
    final token = _tokenController.text.trim();
    if (token.isEmpty) {
      _notice('请先粘贴 API Token');
      return;
    }
    if (widget.onApplyToken == null) {
      _notice('Token 验证尚未接入，未执行');
      _tokenController.clear();
      return;
    }
    try {
      await _run(() async {
        await widget.onApplyToken!(account, token);
        _notice('已为「${account.name}」验证并预填（未保存 Token，未登录）');
      });
    } finally {
      if (mounted) {
        // Only clear what was submitted; never eat newer input.
        if (_tokenController.text.trim() == token) {
          _tokenController.clear();
        }
        setState(() => _showToken = false);
      }
    }
  }

  Future<void> _pasteCookies() async {
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    if (!mounted) return;
    final text = data?.text ?? '';
    if (text.isEmpty) {
      _notice('剪贴板里没有文本');
      return;
    }
    setState(() {
      _cookieController.text = text;
      _detectedFormat = detectCookieFormat(text);
    });
  }

  Future<void> _submitCookies(Account account) async {
    final raw = _cookieController.text.trim();
    if (raw.isEmpty) {
      _notice('请先粘贴 Cookie 内容');
      return;
    }
    final format = _cookieFormat == CookieFormat.auto
        ? detectCookieFormat(raw)
        : _cookieFormat;
    if (format == CookieFormat.auto) {
      _notice('无法识别 Cookie 格式，请手动选择格式后重试');
      return;
    }
    if (widget.onApplyCookies == null) {
      _notice('Cookie 注入尚未接入原生层，未导入');
      return;
    }
    try {
      await _run(() async {
        await widget.onApplyCookies!(account, raw, format);
        _notice('已为「${account.name}」导入 Cookie（${format.label}）');
      });
    } finally {
      if (mounted && _cookieController.text.trim() == raw) {
        _cookieController.clear();
        setState(() => _detectedFormat = null);
      }
    }
  }

  Future<void> _exportMetadata() async {
    final passphrase = _exportPassController.text;
    if (passphrase.length < 12 || passphrase.trim().isEmpty) {
      _notice('导出口令至少 12 位');
      return;
    }
    if (widget.onExportMetadata == null) {
      _notice('元数据导出尚未接入持久化层');
      _exportPassController.clear();
      return;
    }
    await _run(() async {
      final String? payload;
      try {
        payload = await widget.onExportMetadata!(passphrase);
      } finally {
        if (mounted) _exportPassController.clear();
      }
      if (payload == null || payload.isEmpty) {
        _notice('导出失败：没有生成内容');
        return;
      }
      await Clipboard.setData(ClipboardData(text: payload));
      _notice('加密元数据已复制到剪贴板');
    });
  }

  Future<void> _importMetadata() async {
    final payload = _metadataController.text.trim();
    final passphrase = _importPassController.text;
    if (payload.isEmpty) {
      _notice('请先粘贴待导入的元数据');
      return;
    }
    if (passphrase.isEmpty) {
      _notice('请输入导入口令');
      return;
    }
    if (widget.onImportMetadata == null) {
      _notice('元数据导入尚未接入持久化层');
      _importPassController.clear();
      return;
    }
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('导入将替换全部账号'),
        content: const Text(
          '导入是整表替换：现有账号清单会被导入内容取代，'
          '不在导入清单里的账号，其隔离浏览器空间（含 Cookie）会被删除。'
          '同 ID 账号保留原有登录空间。确定继续吗？',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('确定导入'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) {
      // Cancelled: passphrase does not linger; payload stays for retry.
      if (mounted) _importPassController.clear();
      return;
    }
    try {
      await _run(() async {
        await widget.onImportMetadata!(payload, passphrase);
        _notice('元数据导入完成');
      });
    } finally {
      if (mounted) {
        _metadataController.clear();
        _importPassController.clear();
      }
    }
  }
}
