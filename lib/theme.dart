import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';

import 'models.dart';

/// Style tokens distilled from the dsh clone ("雾蓝玻璃 / Mist Glass"):
/// hand-built low-saturation palette (no ColorScheme.fromSeed), mist-blue
/// gradient page, translucent white glass cards with hairline borders,
/// deep-ink text, one restrained accent, five-step radius ladder,
/// 16dp page gutter, system sans with only 400/600 weights.
/// See docs/ui-style.md for the对照 note.
/// Localization delegates every MaterialApp in this app must install:
/// the app declares locale zh-CN, and without these delegates
/// MaterialLocalizations is missing and AppBar/TextField/NavigationBar
/// red-screen at runtime (v0.1.2 device bug). Guarded by
/// test/localizations_test.dart.
const List<LocalizationsDelegate<dynamic>> cfLocalizationsDelegates = [
  GlobalMaterialLocalizations.delegate,
  GlobalWidgetsLocalizations.delegate,
  GlobalCupertinoLocalizations.delegate,
];

abstract final class CfTokens {
  // Light: morning mist.
  static const mistTop = Color(0xFFEBF1FE);
  static const mistBottom = Color(0xFFF6F7FC);
  static const mist = Color(0xFFF0F4FD);
  static const mistLowest = Color(0xFFFBFCFF);
  static const mistLow = Color(0xFFF6F9FE);
  static const mistContainer = Color(0xFFEEF1F9);
  static const mistHigh = Color(0xFFE7EBF4);
  static const mistHighest = Color(0xFFDFE4EE);
  static const ink = Color(0xFF1E232E);
  static const inkMuted = Color(0xFF4F5562);
  static const inkFaint = Color(0xFF646974);
  static const inkGhost = Color(0xFFA1A5AC);
  static const outlineLight = Color(0xFF7E838D);
  static const ruleLight = Color(0xFFDCE0E8);
  static const shadowInk = Color(0xFF0B152D);

  // Dark: deep-sea slate, never pure black.
  static const nightTop = Color(0xFF1D222C);
  static const nightBottom = Color(0xFF1B1C23);
  static const night = Color(0xFF1C1F28);
  static const nightLowest = Color(0xFF14171E);
  static const nightLow = Color(0xFF232730);
  static const nightContainer = Color(0xFF272C36);
  static const nightHigh = Color(0xFF2D323C);
  static const nightHighest = Color(0xFF343944);
  static const paper = Color(0xFFE6E9F0);
  static const paperMuted = Color(0xFFB6BBC5);
  static const paperFaint = Color(0xFF9A9EA9);
  static const outlineDark = Color(0xFF737781);
  static const ruleDark = Color(0xFF343841);

  // Accent (dsh default mist-blue seed) + slate secondary + dusk tertiary.
  static const accent = Color(0xFF4B67B4);
  static const accentPressed = Color(0xFF3D569D);
  static const accentContainer = Color(0xFFDEE8FF);
  static const onAccentContainer = Color(0xFF213262);
  static const accentDark = Color(0xFF97B1F0);
  static const onAccentDark = Color(0xFF121C34);
  static const accentContainerDark = Color(0xFF2E3C5F);
  static const onAccentContainerDark = Color(0xFFD8E1F6);
  static const slate = Color(0xFF545E6F);
  static const slateContainer = Color(0xFFE2E6F0);
  static const slateLift = Color(0xFFB3BED2);
  static const dusk = Color(0xFF6B578F);
  static const duskContainer = Color(0xFFECE5FB);
  static const onDuskContainer = Color(0xFF3B2C54);

  // Semantic status (fixed hues; meaning must not drift with accent).
  static const success = Color(0xFF337250);
  static const successContainer = Color(0xFFD9F0E1);
  static const onSuccessContainer = Color(0xFF1E4630);
  static const warning = Color(0xFF936123);
  static const warningContainer = Color(0xFFF9E9CE);
  static const onWarningContainer = Color(0xFF543A12);
  static const danger = Color(0xFFA54743);
  static const dangerContainer = Color(0xFFFFE2E0);
  static const onDangerContainer = Color(0xFF642724);
  static const dangerLift = Color(0xFFE69089);
  static const dangerContainerDark = Color(0xFF542C29);
  static const onDangerContainerDark = Color(0xFFF8D9D7);
  static const successLift = Color(0xFF8BCCA6);
  static const successContainerDark = Color(0xFF233F2F);
  static const warningLift = Color(0xFFE6BD7C);
  static const warningContainerDark = Color(0xFF4C371D);

  /// Eight fixed identity pairs (pastel container + deep glyph) used for
  /// account avatars and settings group icons, as in dsh.
  static const identity = <Color>[
    Color(0xFFDAECFF), // 晴蓝
    Color(0xFFE9E6FF), // 薰衣
    Color(0xFFF9E1F3), // 藕荷
    Color(0xFFFFE2E0), // 珊瑚
    Color(0xFFF8E6D1), // 麦黄
    Color(0xFFE0EFD8), // 苔绿
    Color(0xFFD3F1E9), // 薄荷
    Color(0xFFD1F0F8), // 湖青
  ];
  static const onIdentity = <Color>[
    Color(0xFF173F65),
    Color(0xFF3E3463),
    Color(0xFF562B4E),
    Color(0xFF602A2A),
    Color(0xFF563500),
    Color(0xFF2A4618),
    Color(0xFF00483D),
    Color(0xFF004552),
  ];

  /// Saturated avatar choices offered in the add/rename dialog; stored in
  /// Account.colorValue. Defaults cycle through these.
  static const avatarChoices = <int>[
    0xFF4B67B4,
    0xFF236185,
    0xFF726291,
    0xFF34766F,
    0xFF97464F,
    0xFF90561A,
    0xFF336F43,
    0xFF6A499B,
  ];

  // Radius ladder (dsh AppShape): xs/sm/md/lg/xl + pill.
  static const radiusXs = 6.0;
  static const radiusSm = 10.0;
  static const radiusMd = 14.0;
  static const radiusLg = 20.0;
  static const radiusXl = 28.0;

  // Spacing (dsh AppSpace): 4-based, 16 page gutter, 24 between groups.
  static const gutter = 16.0;
  static const groupGap = 24.0;
  static const cardPadding = 16.0;
}

ColorScheme _lightScheme() => const ColorScheme(
  brightness: Brightness.light,
  primary: CfTokens.accent,
  onPrimary: Colors.white,
  primaryContainer: CfTokens.accentContainer,
  onPrimaryContainer: CfTokens.onAccentContainer,
  secondary: CfTokens.slate,
  onSecondary: Colors.white,
  secondaryContainer: CfTokens.slateContainer,
  onSecondaryContainer: CfTokens.ink,
  tertiary: CfTokens.dusk,
  onTertiary: Colors.white,
  tertiaryContainer: CfTokens.duskContainer,
  onTertiaryContainer: CfTokens.onDuskContainer,
  error: CfTokens.danger,
  onError: Color(0xFFFDF9F8),
  errorContainer: CfTokens.dangerContainer,
  onErrorContainer: CfTokens.onDangerContainer,
  surface: CfTokens.mist,
  onSurface: CfTokens.ink,
  onSurfaceVariant: CfTokens.inkMuted,
  surfaceDim: CfTokens.mistHighest,
  surfaceBright: CfTokens.mistLowest,
  surfaceContainerLowest: CfTokens.mistLowest,
  surfaceContainerLow: CfTokens.mistLow,
  surfaceContainer: CfTokens.mistContainer,
  surfaceContainerHigh: CfTokens.mistHigh,
  surfaceContainerHighest: CfTokens.mistHighest,
  surfaceTint: Colors.transparent,
  outline: CfTokens.outlineLight,
  outlineVariant: CfTokens.ruleLight,
  shadow: CfTokens.shadowInk,
  scrim: Color(0xFF0B111F),
);

ColorScheme _darkScheme() => const ColorScheme(
  brightness: Brightness.dark,
  primary: CfTokens.accentDark,
  onPrimary: CfTokens.onAccentDark,
  primaryContainer: CfTokens.accentContainerDark,
  onPrimaryContainer: CfTokens.onAccentContainerDark,
  secondary: CfTokens.slateLift,
  onSecondary: Color(0xFF1A2230),
  secondaryContainer: Color(0x17FFFFFF),
  onSecondaryContainer: CfTokens.paper,
  tertiary: Color(0xFFBEAEDE),
  onTertiary: Color(0xFF251C36),
  tertiaryContainer: Color(0xFF3E3451),
  onTertiaryContainer: Color(0xFFE4DDF3),
  error: CfTokens.dangerLift,
  onError: Color(0xFF331513),
  errorContainer: CfTokens.dangerContainerDark,
  onErrorContainer: CfTokens.onDangerContainerDark,
  surface: CfTokens.night,
  onSurface: CfTokens.paper,
  onSurfaceVariant: CfTokens.paperMuted,
  surfaceDim: CfTokens.nightLowest,
  surfaceBright: CfTokens.nightHighest,
  surfaceContainerLowest: CfTokens.nightLowest,
  surfaceContainerLow: CfTokens.nightLow,
  surfaceContainer: CfTokens.nightContainer,
  surfaceContainerHigh: CfTokens.nightHigh,
  surfaceContainerHighest: CfTokens.nightHighest,
  surfaceTint: Colors.transparent,
  outline: CfTokens.outlineDark,
  outlineVariant: CfTokens.ruleDark,
  shadow: Color(0xFF03060D),
  scrim: Colors.black,
);

/// System sans only (no bundled CJK font, as in dsh); weights 400/600.
/// Sizes follow dsh settings geometry: row title 15/1.4, secondary 13.
TextTheme _textTheme(ColorScheme scheme) {
  final base = Typography.material2021(platform: TargetPlatform.android).black
      .apply(bodyColor: scheme.onSurface, displayColor: scheme.onSurface);
  return base.copyWith(
    headlineSmall: base.headlineSmall?.copyWith(
      fontSize: 24,
      fontWeight: FontWeight.w600,
      height: 1.25,
    ),
    titleLarge: base.titleLarge?.copyWith(
      fontSize: 20,
      fontWeight: FontWeight.w600,
      height: 1.3,
    ),
    titleMedium: base.titleMedium?.copyWith(
      fontSize: 16,
      fontWeight: FontWeight.w600,
      height: 1.35,
    ),
    titleSmall: base.titleSmall?.copyWith(
      fontSize: 15,
      fontWeight: FontWeight.w600,
      height: 1.4,
    ),
    bodyLarge: base.bodyLarge?.copyWith(fontSize: 15, height: 1.4),
    bodyMedium: base.bodyMedium?.copyWith(fontSize: 14, height: 1.45),
    bodySmall: base.bodySmall?.copyWith(
      fontSize: 13,
      height: 1.4,
      color: scheme.onSurfaceVariant,
    ),
    labelLarge: base.labelLarge?.copyWith(
      fontSize: 14,
      fontWeight: FontWeight.w600,
    ),
    labelMedium: base.labelMedium?.copyWith(
      fontSize: 12,
      fontWeight: FontWeight.w600,
      height: 1.3,
    ),
    labelSmall: base.labelSmall?.copyWith(fontSize: 11, height: 1.3),
  );
}

/// Cached theme instances: rebuilding ThemeData on every root build
/// invalidates every Theme dependent in the tree for no change.
final ThemeData cfLightTheme = buildCfTheme(Brightness.light);
final ThemeData cfDarkTheme = buildCfTheme(Brightness.dark);

ThemeData buildCfTheme(Brightness brightness) {
  final dark = brightness == Brightness.dark;
  final scheme = dark ? _darkScheme() : _lightScheme();
  final hairline = scheme.outlineVariant;
  return ThemeData(
    useMaterial3: true,
    brightness: brightness,
    colorScheme: scheme,
    textTheme: _textTheme(scheme),
    scaffoldBackgroundColor: scheme.surface,
    appBarTheme: AppBarThemeData(
      backgroundColor: Colors.transparent,
      foregroundColor: scheme.onSurface,
      elevation: 0,
      scrolledUnderElevation: 0,
      centerTitle: false,
      titleTextStyle: TextStyle(
        fontSize: 20,
        fontWeight: FontWeight.w600,
        height: 1.3,
        color: scheme.onSurface,
      ),
    ),
    cardTheme: CardThemeData(
      elevation: 0,
      margin: EdgeInsets.zero,
      color: dark
          ? Colors.white.withValues(alpha: 0.06)
          : Colors.white.withValues(alpha: 0.70),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusLg),
        side: BorderSide(
          color: dark
              ? Colors.white.withValues(alpha: 0.10)
              : CfTokens.shadowInk.withValues(alpha: 0.08),
        ),
      ),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(CfTokens.radiusMd),
        ),
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 14),
        textStyle: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(CfTokens.radiusMd),
        ),
        side: BorderSide(color: hairline),
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 14),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(CfTokens.radiusSm),
        ),
      ),
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: dark
          ? Colors.white.withValues(alpha: 0.06)
          : Colors.white.withValues(alpha: 0.62),
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusMd),
        borderSide: BorderSide(color: hairline),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusMd),
        borderSide: BorderSide(color: hairline),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusMd),
        borderSide: BorderSide(color: scheme.primary, width: 1.5),
      ),
      contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      hintStyle: TextStyle(
        color: dark ? CfTokens.paperFaint : CfTokens.inkFaint,
        fontSize: 15,
      ),
    ),
    chipTheme: ChipThemeData(
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusSm),
      ),
      side: BorderSide(color: hairline),
      labelStyle: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
    ),
    navigationBarTheme: NavigationBarThemeData(
      backgroundColor: dark
          ? CfTokens.nightLow.withValues(alpha: 0.92)
          : Colors.white.withValues(alpha: 0.82),
      indicatorColor: scheme.primaryContainer,
      elevation: 0,
      labelTextStyle: WidgetStateProperty.resolveWith(
        (states) => TextStyle(
          fontSize: 12,
          fontWeight: states.contains(WidgetState.selected)
              ? FontWeight.w600
              : FontWeight.w400,
          color: states.contains(WidgetState.selected)
              ? scheme.onSurface
              : scheme.onSurfaceVariant,
        ),
      ),
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: scheme.surfaceContainerLow,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(
          top: Radius.circular(CfTokens.radiusXl),
        ),
      ),
      showDragHandle: true,
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusXl),
      ),
    ),
    dividerTheme: DividerThemeData(color: hairline, thickness: 1, space: 1),
    snackBarTheme: SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      backgroundColor: dark ? CfTokens.paper : CfTokens.ink,
      contentTextStyle: TextStyle(
        color: dark ? CfTokens.ink : CfTokens.paper,
        fontSize: 14,
      ),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(CfTokens.radiusMd),
      ),
    ),
    listTileTheme: ListTileThemeData(
      contentPadding: const EdgeInsets.symmetric(horizontal: 16),
      titleTextStyle: TextStyle(
        fontSize: 15,
        height: 1.4,
        color: scheme.onSurface,
      ),
      subtitleTextStyle: TextStyle(
        fontSize: 13,
        height: 1.4,
        color: scheme.onSurfaceVariant,
      ),
    ),
  );
}

/// Page backdrop: the mist / night vertical gradient every dsh page sits
/// on. Wrap each page body in this; cards float above it as glass.
class CfBackdrop extends StatelessWidget {
  const CfBackdrop({super.key, required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    return DecoratedBox(
      decoration: BoxDecoration(
        gradient: LinearGradient(
          begin: Alignment.topCenter,
          end: Alignment.bottomCenter,
          colors: dark
              ? const [CfTokens.nightTop, CfTokens.nightBottom]
              : const [CfTokens.mistTop, CfTokens.mistBottom],
        ),
      ),
      child: child,
    );
  }
}

/// Group label above a card (dsh settings style: small, muted, 16 gutter).
class CfSectionHeader extends StatelessWidget {
  const CfSectionHeader(this.title, {super.key, this.subtitle});

  final String title;
  final String? subtitle;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(
        CfTokens.gutter,
        CfTokens.groupGap,
        CfTokens.gutter,
        8,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            title,
            style: theme.textTheme.labelMedium?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
              letterSpacing: 0.4,
            ),
          ),
          if (subtitle != null) ...[
            const SizedBox(height: 2),
            Text(subtitle!, style: theme.textTheme.bodySmall),
          ],
        ],
      ),
    );
  }
}

/// Round tinted icon disc (32dp, 18dp glyph) from dsh settings rows.
/// [tint] picks one of the eight identity pairs.
class CfIconDisc extends StatelessWidget {
  const CfIconDisc(this.icon, {super.key, this.tint = 0, this.danger = false});

  final IconData icon;
  final int tint;
  final bool danger;

  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    final bg = danger
        ? (dark ? CfTokens.dangerContainerDark : CfTokens.dangerContainer)
        : CfTokens.identity[tint % CfTokens.identity.length];
    final fg = danger
        ? (dark ? CfTokens.onDangerContainerDark : CfTokens.onDangerContainer)
        : CfTokens.onIdentity[tint % CfTokens.onIdentity.length];
    return DecoratedBox(
      decoration: ShapeDecoration(color: bg, shape: const CircleBorder()),
      child: SizedBox.square(
        dimension: 32,
        child: Icon(icon, size: 18, color: fg),
      ),
    );
  }
}

/// Account avatar: saturated colour disc with the name's first character,
/// mirroring dsh AccountAvatar (w600, 0.42 of size).
class AccountAvatar extends StatelessWidget {
  const AccountAvatar({super.key, required this.account, this.size = 44});

  final Account account;
  final double size;

  @override
  Widget build(BuildContext context) {
    final color = Color(account.colorValue);
    return DecoratedBox(
      decoration: ShapeDecoration(color: color, shape: const CircleBorder()),
      child: SizedBox.square(
        dimension: size,
        child: Center(
          child: account.initial.isEmpty
              ? Icon(
                  Icons.person_outline,
                  size: size * 0.52,
                  color: Colors.white,
                )
              : Text(
                  account.initial,
                  style: TextStyle(
                    fontSize: size * 0.42,
                    fontWeight: FontWeight.w600,
                    color: Colors.white,
                    height: 1,
                  ),
                ),
        ),
      ),
    );
  }
}

/// Login-state chip. Fixed semantic hues: logged-in green, expired amber,
/// logged-out neutral slate, unknown faint outline.
class LoginStateChip extends StatelessWidget {
  const LoginStateChip({super.key, required this.state});

  final LoginState state;

  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    final scheme = Theme.of(context).colorScheme;
    final (bg, fg, icon) = switch (state) {
      LoginState.loggedIn => (
        dark ? CfTokens.successContainerDark : CfTokens.successContainer,
        dark ? CfTokens.successLift : CfTokens.onSuccessContainer,
        Icons.check_circle_outline,
      ),
      LoginState.expired => (
        dark ? CfTokens.warningContainerDark : CfTokens.warningContainer,
        dark ? CfTokens.warningLift : CfTokens.onWarningContainer,
        Icons.schedule,
      ),
      LoginState.loggedOut => (
        scheme.secondaryContainer,
        scheme.onSurfaceVariant,
        Icons.logout,
      ),
      LoginState.unknown => (
        Colors.transparent,
        dark ? CfTokens.paperFaint : CfTokens.inkFaint,
        Icons.help_outline,
      ),
    };
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(CfTokens.radiusSm),
        border: state == LoginState.unknown
            ? Border.all(color: scheme.outlineVariant)
            : null,
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(icon, size: 13, color: fg),
          const SizedBox(width: 4),
          Text(
            state.label,
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              height: 1.3,
              color: fg,
            ),
          ),
        ],
      ),
    );
  }
}


/// Show a snackbar, replacing any currently visible one instead of
/// queueing behind it (rapid actions otherwise stack stale messages).
void showCfSnackBar(BuildContext context, String message) {
  if (!context.mounted) return;
  // Account names / error text are interpolated into messages; cap the
  // length so a pathological name cannot fill the screen.
  final text = message.length > 140
      ? '${message.substring(0, 140)}…'
      : message;
  ScaffoldMessenger.of(context)
    ..hideCurrentSnackBar()
    ..showSnackBar(SnackBar(content: Text(text)));
}
