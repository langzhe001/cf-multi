import 'package:flutter/material.dart';

import '../store.dart';
import '../theme.dart';

/// Grouped, configurable settings in dsh geometry: 16 gutter, group cards
/// radius-lg, 32dp identity icon discs, 15/1.4 row titles, hairline
/// dividers inset to the text start (60dp).
class SettingsPage extends StatefulWidget {
  const SettingsPage({
    super.key,
    required this.settingsStore,
    this.onClearCache,
    this.version = '0.1.10',
  });

  final SettingsStore settingsStore;

  /// Native hook: clear WebView caches (not login state). Without it the
  /// row reports that it is not wired yet.
  final Future<void> Function()? onClearCache;

  final String version;

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  bool _clearing = false;

  SettingsStore get settingsStore => widget.settingsStore;

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: settingsStore,
      builder: (context, _) {
        final settings = settingsStore.settings;
        return CfBackdrop(
          child: Scaffold(
            backgroundColor: Colors.transparent,
            appBar: AppBar(title: const Text('设置')),
            body: ListView(
              padding: const EdgeInsets.only(bottom: 32),
              children: [
                const CfSectionHeader('控制台'),
                _group(context, [
                  _row(
                    context,
                    icon: Icons.dashboard_outlined,
                    tint: 0,
                    title: '控制台地址',
                    subtitle: settings.dashboardUrl,
                    onTap: () => _editText(
                      context,
                      title: '控制台地址',
                      initial: settings.dashboardUrl,
                      hint: 'https://dash.cloudflare.com/',
                      keyboardType: TextInputType.url,
                      onSave: (value) async {
                        final url = value.trim();
                        if (url.isEmpty) return '地址不能为空';
                        if (!isAllowedDashboardUrl(url)) {
                          return '只允许 https 的 cloudflare.com 域名地址';
                        }
                        try {
                          // Read fresh settings: the dialog may have been
                          // open while another setting changed.
                          await settingsStore.update(
                            settingsStore.settings.copyWith(
                              dashboardUrl: url,
                            ),
                          );
                        } catch (error) {
                          return '保存失败：$error';
                        }
                        return null;
                      },
                    ),
                  ),
                  _row(
                    context,
                    icon: Icons.devices_outlined,
                    tint: 7,
                    title: 'User-Agent 覆盖',
                    subtitle: settings.userAgentOverride.isEmpty
                        ? '使用 WebView 默认值'
                        : settings.userAgentOverride,
                    onTap: () => _editText(
                      context,
                      title: 'User-Agent 覆盖',
                      initial: settings.userAgentOverride,
                      hint: '留空使用默认值',
                      helper: '修改后需重新打开账号页面生效。部分登录验证对 UA 敏感，非必要不要改。',
                      allowEmpty: true,
                      onSave: (value) async {
                        // UA goes into a native header: strip CR/LF so a
                        // pasted value cannot smuggle extra headers.
                        final ua = value
                            .replaceAll(RegExp(r'[\r\n]'), ' ')
                            .trim();
                        try {
                          await settingsStore.update(
                            settingsStore.settings.copyWith(
                              userAgentOverride: ua,
                            ),
                          );
                        } catch (error) {
                          return '保存失败：$error';
                        }
                        return null;
                      },
                    ),
                  ),
                ]),
                const CfSectionHeader('外观'),
                _group(context, [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 14, 16, 14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            const CfIconDisc(
                              Icons.brightness_6_outlined,
                              tint: 1,
                            ),
                            const SizedBox(width: 12),
                            Text(
                              '主题',
                              style: Theme.of(context).textTheme.bodyLarge,
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        SegmentedButton<int>(
                          segments: const [
                            ButtonSegment(
                              value: 0,
                              icon: Icon(Icons.phone_android_outlined),
                              label: Text('跟随系统', maxLines: 1, overflow: TextOverflow.ellipsis),
                            ),
                            ButtonSegment(
                              value: 1,
                              icon: Icon(Icons.light_mode_outlined),
                              label: Text('浅色', maxLines: 1, overflow: TextOverflow.ellipsis),
                            ),
                            ButtonSegment(
                              value: 2,
                              icon: Icon(Icons.dark_mode_outlined),
                              label: Text('深色', maxLines: 1, overflow: TextOverflow.ellipsis),
                            ),
                          ],
                          selected: {settings.themeModeIndex},
                          onSelectionChanged: (selection) async {
                            try {
                              await settingsStore.update(
                                settingsStore.settings.copyWith(
                                  themeModeIndex: selection.first,
                                ),
                              );
                            } catch (error) {
                              if (context.mounted) {
                                showCfSnackBar(
                                  context,
                                  '主题保存失败：$error',
                                );
                              }
                            }
                          },
                        ),
                      ],
                    ),
                  ),
                ]),
                const CfSectionHeader('存储'),
                _group(context, [
                  _row(
                    context,
                    icon: Icons.cleaning_services_outlined,
                    tint: 5,
                    title: '清除网页缓存',
                    subtitle: '只清缓存，不影响各账号登录状态',
                    onTap: () => _clearCache(context),
                  ),
                ]),
                const CfSectionHeader('安全说明'),
                _group(context, [
                  const Padding(
                    padding: EdgeInsets.fromLTRB(16, 14, 16, 14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        _SecurityNote(
                          icon: Icons.lock_outline,
                          text: '每个账号的 Cookie 与网页存储互相隔离，切换账号不会串号。',
                        ),
                        SizedBox(height: 12),
                        _SecurityNote(
                          icon: Icons.key_outlined,
                          text: 'API Token 只在内存中验证后即清除、不落盘；Cookie 只存在各账号隔离空间里，两者都不会随元数据导出。',
                        ),
                        SizedBox(height: 12),
                        _SecurityNote(
                          icon: Icons.visibility_off_outlined,
                          text: '列表里的邮箱提示仅用于识别账号，本应用不保存 Cloudflare 密码。',
                        ),
                        SizedBox(height: 12),
                        _SecurityNote(
                          icon: Icons.warning_amber_outlined,
                          text: '导入的 Cookie 等同于登录凭据，请勿从不可信来源粘贴，也不要分享给他人。',
                        ),
                      ],
                    ),
                  ),
                ]),
                const CfSectionHeader('关于'),
                _group(context, [
                  _row(
                    context,
                    icon: Icons.cloud_outlined,
                    tint: 0,
                    title: 'CF Multi',
                    subtitle: 'Cloudflare 多账号隔离控制台',
                    trailing: Text(
                      '版本 ${widget.version}',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                  ),
                  _row(
                    context,
                    icon: Icons.info_outline,
                    tint: 3,
                    title: '说明',
                    subtitle: '非 Cloudflare 官方应用，与 Cloudflare, Inc. 无关联',
                    onTap: () => showAboutDialog(
                      context: context,
                      applicationName: 'CF Multi',
                      applicationVersion: widget.version,
                      applicationLegalese: '非 Cloudflare 官方应用。Cloudflare 为 Cloudflare, Inc. 的商标。',
                    ),
                  ),
                ]),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _group(BuildContext context, List<Widget> rows) {
    final children = <Widget>[];
    for (var i = 0; i < rows.length; i++) {
      if (i > 0) {
        children.add(const Divider(indent: 60, endIndent: 16));
      }
      children.add(rows[i]);
    }
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: CfTokens.gutter),
      child: Card(child: Column(children: children)),
    );
  }

  Widget _row(
    BuildContext context, {
    required IconData icon,
    required int tint,
    required String title,
    String? subtitle,
    Widget? trailing,
    VoidCallback? onTap,
  }) {
    return ListTile(
      leading: CfIconDisc(icon, tint: tint),
      title: Text(title),
      subtitle: subtitle == null
          ? null
          : Text(subtitle, maxLines: 2, overflow: TextOverflow.ellipsis),
      trailing:
          trailing ??
          (onTap == null
              ? null
              : Icon(
                  Icons.chevron_right,
                  color: Theme.of(context).colorScheme.onSurfaceVariant,
                )),
      onTap: onTap,
    );
  }

  Future<void> _clearCache(BuildContext context) async {
    if (_clearing) return;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('清除网页缓存'),
        content: const Text('将清除所有账号的网页缓存，登录状态不受影响。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialogContext, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(dialogContext, true),
            child: const Text('清除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !context.mounted) return;
    _clearing = true;
    try {
      await _clearCacheConfirmed(context);
    } finally {
      _clearing = false;
    }
  }

  Future<void> _clearCacheConfirmed(BuildContext context) async {
    if (widget.onClearCache == null) {
      showCfSnackBar(context, '缓存清理尚未接入原生层，未执行');
      return;
    }
    try {
      await widget.onClearCache!();
    } catch (error) {
      if (!context.mounted) return;
      showCfSnackBar(context, '缓存清理失败：$error');
      return;
    }
    if (!context.mounted) return;
    showCfSnackBar(context, '网页缓存已清除');
  }

  /// Edit dialog; [onSave] returns an error message to show inline, or
  /// null on success. The dialog widget owns its controller (disposed in
  /// State.dispose, not raced against the pop animation).
  Future<void> _editText(
    BuildContext context, {
    required String title,
    required String initial,
    required String hint,
    String? helper,
    TextInputType? keyboardType,
    bool allowEmpty = false,
    required Future<String?> Function(String value) onSave,
  }) {
    return showDialog<void>(
      context: context,
      builder: (_) => _EditTextDialog(
        title: title,
        initial: initial,
        hint: hint,
        helper: helper,
        keyboardType: keyboardType,
        allowEmpty: allowEmpty,
        onSave: onSave,
      ),
    );
  }
}

class _EditTextDialog extends StatefulWidget {
  const _EditTextDialog({
    required this.title,
    required this.initial,
    required this.hint,
    required this.helper,
    required this.keyboardType,
    required this.allowEmpty,
    required this.onSave,
  });

  final String title;
  final String initial;
  final String hint;
  final String? helper;
  final TextInputType? keyboardType;
  final bool allowEmpty;
  final Future<String?> Function(String value) onSave;

  @override
  State<_EditTextDialog> createState() => _EditTextDialogState();
}

class _EditTextDialogState extends State<_EditTextDialog> {
  late final TextEditingController _controller;
  String? _error;

  @override
  void initState() {
    super.initState();
    _controller = TextEditingController(text: widget.initial);
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    // PopScope covers EVERY exit (barrier tap, system back), not just
    // the buttons: drop focus before the route tears down, or the
    // autofocused field trips '_dependents.isEmpty' (v0.1.6 device).
    return PopScope(
      onPopInvokedWithResult: (didPop, result) {
        if (didPop) FocusScope.of(context).unfocus();
      },
      child: AlertDialog(
      title: Text(widget.title),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: _controller,
              autofocus: true,
              keyboardType: widget.keyboardType,
              autocorrect: false,
              enableSuggestions: false,
              smartDashesType: SmartDashesType.disabled,
              smartQuotesType: SmartQuotesType.disabled,
              decoration: InputDecoration(
                hintText: widget.hint,
                errorText: _error,
              ),
            ),
            if (widget.helper != null) ...[
              const SizedBox(height: 10),
              Text(
                widget.helper!,
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          // Drop focus before popping: an autofocused TextField whose
          // FocusNode is still attached while the dialog tree tears down
          // trips framework '_dependents.isEmpty' on device (v0.1.6).
          onPressed: () {
            FocusScope.of(context).unfocus();
            Navigator.pop(context);
          },
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: () async {
            if (!widget.allowEmpty && _controller.text.trim().isEmpty) {
              setState(() => _error = '不能为空');
              return;
            }
            final result = await widget.onSave(_controller.text);
            if (!mounted) return;
            if (result != null) {
              setState(() => _error = result);
              return;
            }
            FocusScope.of(context).unfocus();
            Navigator.pop(context);
          },
          child: const Text('保存'),
        ),
      ],
      ),
    );
  }
}

class _SecurityNote extends StatelessWidget {
  const _SecurityNote({required this.icon, required this.text});

  final IconData icon;
  final String text;

  @override
  Widget build(BuildContext context) {
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Icon(
          icon,
          size: 18,
          color: Theme.of(context).colorScheme.onSurfaceVariant,
        ),
        const SizedBox(width: 12),
        Expanded(
          child: Text(text, style: Theme.of(context).textTheme.bodyMedium),
        ),
      ],
    );
  }
}
