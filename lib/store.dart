import 'package:flutter/foundation.dart';

import 'models.dart';

/// Account state the UI depends on.
///
/// The persistence slice replaces [InMemoryAccountStore] with a disk-backed
/// implementation; pages only ever talk to this interface. Implementations
/// must call [notifyListeners] after every mutation.
abstract class AccountStore extends ChangeNotifier {
  /// All accounts, sorted by [Account.sortOrder] ascending.
  List<Account> get accounts;

  /// Id of the account last opened / fast-switched to, if any.
  String? get activeAccountId;

  Account? byId(String id);

  Future<Account> add({
    required String name,
    required int colorValue,
    String? emailHint,
    String? cfAccountId,
  });

  Future<void> update(Account account);

  Future<void> remove(String id);

  /// Persist a new display order; [orderedIds] is the full list in order.
  Future<void> reorder(List<String> orderedIds);

  Future<void> setActive(String? id);

  Future<void> setLoginState(String id, LoginState state);
}

/// UI-development store: keeps everything in memory, seeds nothing.
/// Persistence slice swaps this out in main.dart.
class InMemoryAccountStore extends AccountStore {
  InMemoryAccountStore([Iterable<Account> seed = const []])
    : _accounts = List<Account>.of(seed);

  final List<Account> _accounts;
  String? _activeAccountId;
  int _counter = 0;

  @override
  List<Account> get accounts {
    final sorted = List<Account>.of(_accounts)
      ..sort((a, b) => a.sortOrder.compareTo(b.sortOrder));
    return List<Account>.unmodifiable(sorted);
  }

  @override
  String? get activeAccountId => _activeAccountId;

  @override
  Account? byId(String id) {
    for (final account in _accounts) {
      if (account.id == id) return account;
    }
    return null;
  }

  @override
  Future<Account> add({
    required String name,
    required int colorValue,
    String? emailHint,
    String? cfAccountId,
  }) async {
    final now = DateTime.now();
    final account = Account(
      id: 'acct-${now.microsecondsSinceEpoch}-${_counter++}',
      name: name.trim(),
      colorValue: colorValue,
      sortOrder: _accounts.length,
      emailHint: _blankToNull(emailHint),
      cfAccountId: _blankToNull(cfAccountId),
      createdAt: now,
    );
    _accounts.add(account);
    notifyListeners();
    return account;
  }

  @override
  Future<void> update(Account account) async {
    final index = _accounts.indexWhere((a) => a.id == account.id);
    if (index < 0 || _accounts[index] == account) return;
    _accounts[index] = account;
    notifyListeners();
  }

  @override
  Future<void> remove(String id) async {
    if (!_accounts.any((a) => a.id == id)) return;
    _accounts.removeWhere((a) => a.id == id);
    if (_activeAccountId == id) _activeAccountId = null;
    _renumber();
    notifyListeners();
  }

  @override
  Future<void> reorder(List<String> orderedIds) async {
    // Same contract as the persistent store: never drop accounts the
    // caller forgot to list, never duplicate on repeated ids.
    final byIdMap = {for (final a in _accounts) a.id: a};
    _accounts
      ..clear()
      ..addAll([
        for (final id in orderedIds)
          if (byIdMap[id] != null) byIdMap.remove(id)!,
        ...byIdMap.values,
      ]);
    _renumber();
    notifyListeners();
  }

  @override
  Future<void> setActive(String? id) async {
    if (_activeAccountId == id) return;
    _activeAccountId = id;
    notifyListeners();
  }

  @override
  Future<void> setLoginState(String id, LoginState state) async {
    final account = byId(id);
    if (account == null || account.loginState == state) return;
    await update(account.copyWith(loginState: state));
  }

  void _renumber() {
    for (var i = 0; i < _accounts.length; i++) {
      _accounts[i] = _accounts[i].copyWith(sortOrder: i);
    }
  }

  static String? _blankToNull(String? value) {
    final trimmed = value?.trim();
    return (trimmed == null || trimmed.isEmpty) ? null : trimmed;
  }
}

/// The dashboard entry point may only ever be an https Cloudflare host:
/// an editable arbitrary URL would let a lookalike page harvest the
/// credentials typed into an account's isolated WebView.
bool isAllowedDashboardUrl(String url) {
  final uri = Uri.tryParse(url.trim());
  if (uri == null || uri.scheme != 'https' || uri.userInfo.isNotEmpty) {
    return false;
  }
  final host = uri.host.toLowerCase();
  return host == 'cloudflare.com' || host.endsWith('.cloudflare.com');
}

/// User-configurable app settings shown on the settings page.
class CfSettings {
  const CfSettings({
    this.dashboardUrl = 'https://dash.cloudflare.com/',
    this.userAgentOverride = '',
    this.themeModeIndex = 0, // 0 system, 1 light, 2 dark
  });

  final String dashboardUrl;

  /// Empty = WebView default user agent.
  final String userAgentOverride;
  final int themeModeIndex;

  CfSettings copyWith({
    String? dashboardUrl,
    String? userAgentOverride,
    int? themeModeIndex,
  }) {
    return CfSettings(
      dashboardUrl: dashboardUrl ?? this.dashboardUrl,
      userAgentOverride: userAgentOverride ?? this.userAgentOverride,
      themeModeIndex: themeModeIndex ?? this.themeModeIndex,
    );
  }

  @override
  bool operator ==(Object other) =>
      other is CfSettings &&
      other.dashboardUrl == dashboardUrl &&
      other.userAgentOverride == userAgentOverride &&
      other.themeModeIndex == themeModeIndex;

  @override
  int get hashCode =>
      Object.hash(dashboardUrl, userAgentOverride, themeModeIndex);

  Map<String, Object?> toJson() => <String, Object?>{
    'dashboardUrl': dashboardUrl,
    'userAgentOverride': userAgentOverride,
    'themeModeIndex': themeModeIndex,
  };

  factory CfSettings.fromJson(Map<String, Object?> json) {
    // Stored data is untrusted input: wrong field types must degrade
    // to defaults, not throw TypeError past the fatal-screen mapping.
    final url = json['dashboardUrl'];
    final ua = json['userAgentOverride'];
    final theme = json['themeModeIndex'];
    return CfSettings(
      dashboardUrl: _sanitizeDashboardUrl(url is String ? url : null),
      userAgentOverride: ua is String
          ? ua.replaceAll(RegExp(r'[\r\n]'), ' ').trim()
          : '',
      // Clamp: an out-of-range index leaves SegmentedButton with no
      // matching segment (debug assert).
      themeModeIndex: theme is num ? theme.toInt().clamp(0, 2) : 0,
    );
  }

  static String _sanitizeDashboardUrl(String? url) =>
      (url != null && isAllowedDashboardUrl(url))
      ? url
      : 'https://dash.cloudflare.com/';
}

/// Settings state; persistence slice provides the disk-backed version.
abstract class SettingsStore extends ChangeNotifier {
  CfSettings get settings;
  Future<void> update(CfSettings settings);
}

class InMemorySettingsStore extends SettingsStore {
  InMemorySettingsStore([this._settings = const CfSettings()]);

  CfSettings _settings;

  @override
  CfSettings get settings => _settings;

  @override
  Future<void> update(CfSettings settings) async {
    if (settings == _settings) return;
    _settings = settings;
    notifyListeners();
  }
}
