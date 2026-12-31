import 'package:flutter/material.dart';

import '../models.dart';
import '../store.dart';
import '../theme.dart';

/// Account list: search, add / rename / delete (long-press menu),
/// reorder mode, avatar colour, login-state chip, tap to open,
/// fast-switch button that only marks the active account.
class AccountListPage extends StatefulWidget {
  const AccountListPage({
    super.key,
    required this.store,
    required this.onOpenAccount,
    this.onDeleteAccountData,
  });

  final AccountStore store;

  /// Tap / "打开控制台": host pushes the dashboard for this account.
  final void Function(Account account) onOpenAccount;

  /// Optional native hook: wipe this account's WebView profile data when
  /// the account itself is deleted. UI still deletes the record either way.
  final Future<void> Function(Account account)? onDeleteAccountData;

  @override
  State<AccountListPage> createState() => _AccountListPageState();
}

class _AccountListPageState extends State<AccountListPage> {
  final _searchController = TextEditingController();
  String _query = '';
  bool _reorderMode = false;
  bool _opening = false;

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  List<Account> _visible(List<Account> all) {
    final q = _query.trim().toLowerCase();
    if (q.isEmpty) return all;
    return all.where((a) {
      return a.name.toLowerCase().contains(q) ||
          (a.emailHint?.toLowerCase().contains(q) ?? false) ||
          (a.cfAccountId?.toLowerCase().contains(q) ?? false);
    }).toList();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.store,
      builder: (context, _) {
        final all = widget.store.accounts;
        final visible = _visible(all);
        final searching = _query.trim().isNotEmpty;
        // Reorder is only meaningful on the full, unfiltered list with
        // at least two accounts. Gating here (not just at entry points)
        // also covers accounts being deleted while reorder mode is on:
        // dragging a filtered subset must never write back as the full
        // order and drop the unmatched accounts.
        final effectiveReorder =
            _reorderMode && all.length > 1 && !searching;
        return CfBackdrop(
          child: Scaffold(
            backgroundColor: Colors.transparent,
            appBar: AppBar(
              title: const Text('账号'),
              actions: [
                if (all.length > 1 && !searching)
                  IconButton(
                    tooltip: effectiveReorder ? '完成排序' : '调整顺序',
                    icon: Icon(effectiveReorder ? Icons.check : Icons.swap_vert),
                    onPressed: () =>
                        setState(() => _reorderMode = !_reorderMode),
                  ),
                IconButton(
                  tooltip: '添加账号',
                  icon: const Icon(Icons.add),
                  onPressed: () => _showEditDialog(),
                ),
              ],
            ),
            body: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(
                    CfTokens.gutter,
                    4,
                    CfTokens.gutter,
                    12,
                  ),
                  child: TextField(
                    controller: _searchController,
                    onChanged: (value) => setState(() {
                      _query = value;
                      if (value.trim().isNotEmpty) _reorderMode = false;
                    }),
                    decoration: InputDecoration(
                      hintText: '搜索账号名称、邮箱或 Account ID',
                      prefixIcon: const Icon(Icons.search, size: 20),
                      suffixIcon: searching
                          ? IconButton(
                              tooltip: '清除搜索',
                              icon: const Icon(Icons.clear, size: 18),
                              onPressed: () {
                                _searchController.clear();
                                setState(() => _query = '');
                              },
                            )
                          : null,
                    ),
                  ),
                ),
                if (effectiveReorder)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(
                      CfTokens.gutter,
                      0,
                      CfTokens.gutter,
                      8,
                    ),
                    child: Row(
                      children: [
                        Icon(
                          Icons.drag_indicator,
                          size: 16,
                          color: Theme.of(context).colorScheme.onSurfaceVariant,
                        ),
                        const SizedBox(width: 6),
                        Expanded(
                          child: Text(
                            '用上下箭头或长按手柄拖动调整顺序，完成后点右上角对勾',
                            style: Theme.of(context).textTheme.bodySmall,
                          ),
                        ),
                      ],
                    ),
                  ),
                Expanded(
                  child: visible.isEmpty
                      ? _emptyView(context, searching: searching)
                      : effectiveReorder
                      ? _reorderList(context, visible)
                      : _accountList(context, visible),
                ),
              ],
            ),
            floatingActionButton: FloatingActionButton.extended(
              onPressed: () => _showEditDialog(),
              icon: const Icon(Icons.person_add_alt),
              label: const Text('添加账号'),
            ),
          ),
        );
      },
    );
  }

  Widget _emptyView(BuildContext context, {required bool searching}) {
    final theme = Theme.of(context);
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            CfIconDisc(
              searching ? Icons.search_off : Icons.cloud_outlined,
              tint: 0,
            ),
            const SizedBox(height: 16),
            Text(
              searching ? '没有匹配的账号' : '还没有账号',
              style: theme.textTheme.titleMedium,
            ),
            const SizedBox(height: 6),
            Text(
              searching
                  ? '换个关键词，或清除搜索查看全部账号。'
                  : '添加一个账号后，每个账号的登录状态互相隔离，\n点开即可进入 Cloudflare 控制台。',
              textAlign: TextAlign.center,
              style: theme.textTheme.bodySmall,
            ),
            if (!searching) ...[
              const SizedBox(height: 20),
              FilledButton.icon(
                onPressed: () => _showEditDialog(),
                icon: const Icon(Icons.add),
                label: const Text('添加账号'),
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _accountList(BuildContext context, List<Account> visible) {
    return ListView.separated(
      padding: const EdgeInsets.fromLTRB(
        CfTokens.gutter,
        0,
        CfTokens.gutter,
        96,
      ),
      itemCount: visible.length,
      separatorBuilder: (_, __) => const SizedBox(height: 10),
      itemBuilder: (context, index) => _accountCard(context, visible[index]),
    );
  }

  Widget _reorderList(BuildContext context, List<Account> visible) {
    return ReorderableListView.builder(
      padding: const EdgeInsets.fromLTRB(
        CfTokens.gutter,
        0,
        CfTokens.gutter,
        96,
      ),
      itemCount: visible.length,
      buildDefaultDragHandles: false,
      // onReorderItem's newIndex is already adjusted for the removed item.
      onReorderItem: (oldIndex, newIndex) =>
          _applyReorder(context, visible, oldIndex, newIndex),
      itemBuilder: (context, index) {
        final account = visible[index];
        return Padding(
          key: ValueKey(account.id),
          padding: const EdgeInsets.only(bottom: 10),
          child: _accountCard(
            context,
            account,
            dragIndex: index,
            dragCount: visible.length,
            onMove: (delta) =>
                _applyReorder(context, visible, index, index + delta),
          ),
        );
      },
    );
  }

  Future<void> _applyReorder(
    BuildContext context,
    List<Account> visible,
    int oldIndex,
    int newIndex,
  ) async {
    if (newIndex < 0 || newIndex >= visible.length) return;
    final ids = visible.map((a) => a.id).toList();
    ids.insert(newIndex, ids.removeAt(oldIndex));
    // Merge into the CURRENT full list: accounts added/removed while
    // reordering must not be dropped by a stale snapshot.
    final current = widget.store.accounts.map((a) => a.id).toList();
    final merged = [
      for (final id in ids)
        if (current.contains(id)) id,
      for (final id in current)
        if (!ids.contains(id)) id,
    ];
    try {
      await widget.store.reorder(merged);
    } catch (error) {
      if (mounted) showCfSnackBar(context, '排序保存失败：$error');
    }
  }

  Widget _accountCard(
    BuildContext context,
    Account account, {
    int? dragIndex,
    int dragCount = 0,
    void Function(int delta)? onMove,
  }) {
    final theme = Theme.of(context);
    final isActive = widget.store.activeAccountId == account.id;
    final subtitle = [
      if (account.emailHint?.trim().isNotEmpty ?? false) account.emailHint!,
      if (account.cfAccountId?.trim().isNotEmpty ?? false)
        'ID ${account.cfAccountId}',
    ].join(' · ');
    return Card(
      child: InkWell(
        borderRadius: BorderRadius.circular(CfTokens.radiusLg),
        onTap: dragIndex != null ? null : () => _open(account),
        onLongPress: dragIndex != null ? null : () => _showAccountMenu(account),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 14, 8, 14),
          child: Row(
            children: [
              AccountAvatar(account: account),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Flexible(
                          child: Text(
                            account.name,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: theme.textTheme.titleSmall,
                          ),
                        ),
                        if (isActive) ...[
                          const SizedBox(width: 6),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 1,
                            ),
                            decoration: BoxDecoration(
                              color: theme.colorScheme.primaryContainer,
                              borderRadius: BorderRadius.circular(
                                CfTokens.radiusXs,
                              ),
                            ),
                            child: Text(
                              '当前',
                              style: TextStyle(
                                fontSize: 11,
                                fontWeight: FontWeight.w600,
                                color: theme.colorScheme.onPrimaryContainer,
                              ),
                            ),
                          ),
                        ],
                      ],
                    ),
                    if (subtitle.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(
                        subtitle,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.bodySmall,
                      ),
                    ],
                    const SizedBox(height: 6),
                    LoginStateChip(state: account.loginState),
                  ],
                ),
              ),
              if (dragIndex != null) ...[
                // Move buttons are the guaranteed path (drag gestures
                // proved unreliable in this card layout, CI runs 11-14);
                // the long-press handle stays as a secondary affordance.
                IconButton(
                  tooltip: '上移',
                  icon: const Icon(Icons.arrow_upward),
                  onPressed: dragIndex > 0 ? () => onMove?.call(-1) : null,
                ),
                IconButton(
                  tooltip: '下移',
                  icon: const Icon(Icons.arrow_downward),
                  onPressed: dragIndex < dragCount - 1
                      ? () => onMove?.call(1)
                      : null,
                ),
                ReorderableDelayedDragStartListener(
                  index: dragIndex,
                  child: const Padding(
                    padding: EdgeInsets.all(10),
                    child: Icon(Icons.drag_handle),
                  ),
                ),
              ]
              else ...[
                IconButton(
                  tooltip: isActive ? '已是当前账号' : '快速切换为当前账号',
                  icon: Icon(
                    isActive ? Icons.check_circle : Icons.swap_horiz,
                    color: isActive ? theme.colorScheme.primary : null,
                  ),
                  onPressed: isActive ? null : () => _fastSwitch(account),
                ),
                IconButton(
                  tooltip: '更多操作',
                  icon: const Icon(Icons.more_vert),
                  onPressed: () => _showAccountMenu(account),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Future<void> _open(Account account) async {
    if (_opening) return;
    // Snapshot may be stale (deleted while the menu was open).
    final current = widget.store.byId(account.id);
    if (current == null) {
      showCfSnackBar(context, '该账号已被删除');
      return;
    }
    _opening = true;
    try {
      await widget.store.setActive(current.id);
    } catch (error) {
      if (!mounted) return;
      showCfSnackBar(context, '打开失败：$error');
      return;
    } finally {
      _opening = false;
    }
    if (!mounted) return;
    widget.onOpenAccount(current);
  }

  Future<void> _fastSwitch(Account account) async {
    try {
      await widget.store.setActive(account.id);
    } catch (error) {
      if (!mounted) return;
      showCfSnackBar(context, '切换失败：$error');
      return;
    }
    if (!mounted) return;
    showCfSnackBar(context, '已切换为当前账号：${account.name}');
  }

  Future<void> _showAccountMenu(Account account) async {
    final action = await showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      builder: (sheetContext) => SafeArea(
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              ListTile(
                leading: AccountAvatar(account: account, size: 36),
                title: Text(
                  account.name,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              subtitle: Text(account.loginState.label),
            ),
            const Divider(),
            ListTile(
              leading: const Icon(Icons.open_in_browser),
              title: const Text('打开控制台'),
              onTap: () => Navigator.pop(sheetContext, 'open'),
            ),
            ListTile(
              leading: const Icon(Icons.swap_horiz),
              title: const Text('快速切换为当前账号'),
              onTap: () => Navigator.pop(sheetContext, 'switch'),
            ),
            ListTile(
              leading: const Icon(Icons.edit_outlined),
              title: const Text('重命名 / 编辑'),
              onTap: () => Navigator.pop(sheetContext, 'edit'),
            ),
            if (widget.store.accounts.length > 1 &&
                _query.trim().isEmpty)
              ListTile(
                leading: const Icon(Icons.swap_vert),
                title: const Text('调整顺序'),
                onTap: () => Navigator.pop(sheetContext, 'reorder'),
              ),
            ListTile(
              leading: Icon(
                Icons.delete_outline,
                color: Theme.of(sheetContext).colorScheme.error,
              ),
              title: Text(
                '删除账号',
                style: TextStyle(
                  color: Theme.of(sheetContext).colorScheme.error,
                ),
              ),
              onTap: () => Navigator.pop(sheetContext, 'delete'),
            ),
              const SizedBox(height: 8),
            ],
          ),
        ),
      ),
    );
    if (!mounted || action == null) return;
    switch (action) {
      case 'open':
        await _open(account);
      case 'switch':
        await _fastSwitch(account);
      case 'edit':
        await _showEditDialog(existing: account);
      case 'reorder':
        setState(() => _reorderMode = true);
      case 'delete':
        await _confirmDelete(account);
    }
  }

  Future<void> _confirmDelete(Account account) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('删除账号'),
        content: Text(
          '删除「${account.name}」后，该账号在本机保存的登录状态与网页数据会被一并清除，无法恢复。云端账号本身不受影响。',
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
            child: const Text('删除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    try {
      await widget.onDeleteAccountData?.call(account);
      await widget.store.remove(account.id);
    } catch (error) {
      if (!mounted) return;
      showCfSnackBar(context, '删除失败，账号记录保留：$error');
      return;
    }
    if (!mounted) return;
    showCfSnackBar(context, '已删除账号：${account.name}');
  }

  Future<void> _showEditDialog({Account? existing}) async {
    final initialColor =
        existing?.colorValue ??
        CfTokens.avatarChoices[widget.store.accounts.length %
            CfTokens.avatarChoices.length];
    // The dialog is its own StatefulWidget owning its controllers:
    // disposing dialog-local controllers right after `await showDialog`
    // races the pop animation, which can still rebuild the TextFields
    // with disposed controllers. State.dispose is the official pairing.
    final result = await showDialog<_EditAccountResult>(
      context: context,
      builder: (_) => _EditAccountDialog(
        existing: existing,
        initialColor: initialColor,
      ),
    );
    if (result == null || !mounted) return;
    try {
      await _saveAccount(
        existing,
        result.name,
        result.email,
        result.cfId,
        result.colorValue,
      );
    } catch (error) {
      if (!mounted) return;
      showCfSnackBar(context, '保存失败：$error');
    }
  }

  Future<void> _saveAccount(
    Account? existing,
    String name,
    String email,
    String cfId,
    int colorValue,
  ) async {
    if (existing == null) {
      final created = await widget.store.add(
        name: name,
        colorValue: colorValue,
        emailHint: email.isEmpty ? null : email,
        cfAccountId: cfId.isEmpty ? null : cfId,
      );
      if (!mounted) return;
      showCfSnackBar(context, '已添加账号：${created.name}，点开即可登录');
    } else {
      // Base the edit on the store's current record so a background
      // login-state/sort change is not overwritten by the dialog's
      // stale snapshot.
      final base = widget.store.byId(existing.id) ?? existing;
      await widget.store.update(
        base.copyWith(
          name: name,
          colorValue: colorValue,
          emailHint: email.isEmpty ? null : email,
          clearEmailHint: email.isEmpty,
          cfAccountId: cfId.isEmpty ? null : cfId,
          clearCfAccountId: cfId.isEmpty,
        ),
      );
    }
  }
}


typedef _EditAccountResult = ({
  String name,
  String email,
  String cfId,
  int colorValue,
});

class _EditAccountDialog extends StatefulWidget {
  const _EditAccountDialog({required this.existing, required this.initialColor});

  final Account? existing;
  final int initialColor;

  @override
  State<_EditAccountDialog> createState() => _EditAccountDialogState();
}

class _EditAccountDialogState extends State<_EditAccountDialog> {
  late final TextEditingController _nameController;
  late final TextEditingController _emailController;
  late final TextEditingController _cfIdController;
  late int _colorValue;
  String? _nameError;

  @override
  void initState() {
    super.initState();
    _nameController = TextEditingController(text: widget.existing?.name ?? '');
    _emailController = TextEditingController(
      text: widget.existing?.emailHint ?? '',
    );
    _cfIdController = TextEditingController(
      text: widget.existing?.cfAccountId ?? '',
    );
    _colorValue = widget.initialColor;
  }

  @override
  void dispose() {
    _nameController.dispose();
    _emailController.dispose();
    _cfIdController.dispose();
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
      title: Text(widget.existing == null ? '添加账号' : '编辑账号'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: _nameController,
              autofocus: true,
              autocorrect: false,
              smartDashesType: SmartDashesType.disabled,
              smartQuotesType: SmartQuotesType.disabled,
              textInputAction: TextInputAction.next,
              decoration: InputDecoration(
                labelText: '账号名称',
                hintText: '例如：主账号 / 客户 A',
                errorText: _nameError,
              ),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _emailController,
              keyboardType: TextInputType.emailAddress,
              textInputAction: TextInputAction.next,
              decoration: const InputDecoration(
                labelText: '邮箱提示（可选）',
                hintText: '仅用于列表识别，不保存密码',
              ),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _cfIdController,
              textInputAction: TextInputAction.done,
              decoration: const InputDecoration(
                labelText: 'Cloudflare Account ID（可选）',
                hintText: '控制台地址中的 32 位 ID',
              ),
            ),
            const SizedBox(height: 16),
            Text('头像颜色', style: Theme.of(context).textTheme.labelMedium),
            const SizedBox(height: 8),
            Wrap(
              spacing: 10,
              runSpacing: 10,
              children: [
                for (final choice in CfTokens.avatarChoices)
                  InkWell(
                    customBorder: const CircleBorder(),
                    onTap: () => setState(() => _colorValue = choice),
                    child: Container(
                      width: 36,
                      height: 36,
                      decoration: BoxDecoration(
                        color: Color(choice),
                        shape: BoxShape.circle,
                        border: _colorValue == choice
                            ? Border.all(
                                color: Theme.of(context).colorScheme.onSurface,
                                width: 2.5,
                              )
                            : null,
                      ),
                      child: _colorValue == choice
                          ? const Icon(
                              Icons.check,
                              size: 18,
                              color: Colors.white,
                            )
                          : null,
                    ),
                  ),
              ],
            ),
          ],
        ),
      ),
      actions: [
        TextButton(
          // Drop focus before popping (see settings dialog): autofocused
          // TextField teardown races the pop and trips
          // '_dependents.isEmpty' on device (v0.1.6).
          onPressed: () {
            FocusScope.of(context).unfocus();
            Navigator.pop(context);
          },
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: () {
            final name = _nameController.text.trim();
            if (name.isEmpty) {
              // Inline error: a snackbar would render under the dialog
              // barrier and never be seen.
              setState(() => _nameError = '请填写账号名称');
              return;
            }
            FocusScope.of(context).unfocus();
            Navigator.pop(context, (
              name: name,
              email: _emailController.text.trim(),
              cfId: _cfIdController.text.trim(),
              colorValue: _colorValue,
            ));
          },
          child: Text(widget.existing == null ? '添加' : '保存'),
        ),
      ],
      ),
    );
  }
}
