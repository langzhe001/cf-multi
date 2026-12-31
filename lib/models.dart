/// Pure-Dart account model. No Flutter imports: persistence and native
/// slices can depend on this file without pulling in the UI.
library;

/// Login state of one Cloudflare account profile, as last detected by the
/// WebView / native slice. The UI only renders it; it never probes.
enum LoginState {
  /// Never checked yet (freshly added or imported).
  unknown,

  /// Checked: no valid session, user has not signed in.
  loggedOut,

  /// Checked: session is valid.
  loggedIn,

  /// Was signed in, session expired; user must sign in again.
  expired,
}

extension LoginStateLabel on LoginState {
  /// Chinese chip copy, shared by list / switcher / dashboard.
  String get label => switch (this) {
    LoginState.unknown => '未检测',
    LoginState.loggedOut => '未登录',
    LoginState.loggedIn => '已登录',
    LoginState.expired => '失效需重登',
  };

  static LoginState fromName(String? name) => LoginState.values.firstWhere(
    (s) => s.name == name,
    orElse: () => LoginState.unknown,
  );
}

/// One isolated Cloudflare account profile.
///
/// [colorValue] is an ARGB int (identity/avatar tint), kept as a plain int
/// so this file stays Flutter-free. [emailHint] is a display hint only
/// (e.g. masked email), never a credential. [cfAccountId] is the
/// Cloudflare account id when known (from API token import / dashboard),
/// used for labelling and deep links, not for auth.
class Account {
  const Account({
    required this.id,
    required this.name,
    required this.colorValue,
    this.loginState = LoginState.unknown,
    this.sortOrder = 0,
    this.emailHint,
    this.cfAccountId,
    required this.createdAt,
  });

  /// Stable local id; also the WebView profile / data partition key.
  final String id;
  final String name;
  final int colorValue;
  final LoginState loginState;

  /// Ascending display order in the account list.
  final int sortOrder;
  final String? emailHint;
  final String? cfAccountId;
  final DateTime createdAt;

  /// First character for the avatar fallback, or '' when unnamed.
  String get initial {
    final trimmed = name.trim();
    if (trimmed.isEmpty) return '';
    return String.fromCharCodes(trimmed.runes.take(1));
  }

  Account copyWith({
    String? name,
    int? colorValue,
    LoginState? loginState,
    int? sortOrder,
    String? emailHint,
    bool clearEmailHint = false,
    String? cfAccountId,
    bool clearCfAccountId = false,
  }) {
    return Account(
      id: id,
      name: name ?? this.name,
      colorValue: colorValue ?? this.colorValue,
      loginState: loginState ?? this.loginState,
      sortOrder: sortOrder ?? this.sortOrder,
      emailHint: clearEmailHint ? null : (emailHint ?? this.emailHint),
      cfAccountId: clearCfAccountId ? null : (cfAccountId ?? this.cfAccountId),
      createdAt: createdAt,
    );
  }

  Map<String, Object?> toJson() => <String, Object?>{
    'id': id,
    'name': name,
    'colorValue': colorValue,
    'loginState': loginState.name,
    'sortOrder': sortOrder,
    'emailHint': emailHint,
    'cfAccountId': cfAccountId,
    'createdAt': createdAt.toUtc().toIso8601String(),
  };

  factory Account.fromJson(Map<String, Object?> json) {
    final rawId = json['id'];
    final id = rawId is String ? rawId : '';
    if (id.isEmpty) {
      // An empty id would key two accounts to the same WebView profile
      // ('webview-'), breaking per-account isolation. Treat as corrupt.
      throw const FormatException('account record has an empty id');
    }
    String? str(Object? v) => v is String ? v : null;
    final rawColor = json['colorValue'];
    var color = rawColor is num ? rawColor.toInt() : 0xFF4B67B4;
    // A transparent avatar (alpha 0) renders invisible; force opaque.
    if ((color >> 24) & 0xFF == 0) color |= 0xFF000000;
    final rawSort = json['sortOrder'];
    return Account(
      id: id,
      name: str(json['name']) ?? '',
      colorValue: color,
      loginState: LoginStateLabel.fromName(str(json['loginState'])),
      sortOrder: rawSort is num ? rawSort.toInt() : 0,
      emailHint: str(json['emailHint']),
      cfAccountId: str(json['cfAccountId']),
      createdAt:
          DateTime.tryParse(str(json['createdAt']) ?? '') ??
          DateTime.fromMillisecondsSinceEpoch(0, isUtc: true),
    );
  }

  @override
  bool operator ==(Object other) =>
      other is Account &&
      other.id == id &&
      other.name == name &&
      other.colorValue == colorValue &&
      other.loginState == loginState &&
      other.sortOrder == sortOrder &&
      other.emailHint == emailHint &&
      other.cfAccountId == cfAccountId &&
      other.createdAt == createdAt;

  @override
  int get hashCode => Object.hash(
    id,
    name,
    colorValue,
    loginState,
    sortOrder,
    emailHint,
    cfAccountId,
    createdAt,
  );

  @override
  // No account name: toString ends up in logs/error text.
  String toString() => 'Account($id, ${loginState.name})';
}
