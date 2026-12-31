// Full clickable-path coverage gate (postmortem 2026-12-31).
//
// Three device red screens in a row were all interaction paths no test
// had ever pumped: locale delegates, dialog cancel with an autofocused
// field, dialog barrier/back dismissal. Rule from the postmortem:
// every tappable path pumps the REAL root or REAL page here and asserts
// takeException() == null. New UI paths must add a case here.
//
// Not covered (needs device/native): real AndroidView + MULTI_PROFILE
// isolation, real IME/keyboard timing, native channel implementations,
// release-mode behaviour. See docs/postmortem-2026-12-31.md.
import 'package:cf_multi/core/account_store.dart' as core;
import 'package:cf_multi/main.dart';
import 'package:cf_multi/models.dart';
import 'package:cf_multi/native_bridge.dart';
import 'package:cf_multi/pages/dashboard_page.dart';
import 'package:cf_multi/pages/import_page.dart';
import 'package:cf_multi/pages/settings_page.dart';
import 'package:cf_multi/store.dart';
import 'package:cf_multi/theme.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

Future<LoadedApp> seededLoaded({
  List<String> names = const [],
  int themeModeIndex = 0,
}) async {
  final kv = core.InMemoryKvStore();
  final accountStore = PersistentAccountStore(
    coreStore: core.AccountStore(kv: kv),
    kv: kv,
  );
  for (final name in names) {
    await accountStore.add(name: name, colorValue: 0xFF4B67B4);
  }
  final settingsStore = PersistentSettingsStore(kv: kv);
  if (themeModeIndex != 0) {
    await settingsStore.update(CfSettings(themeModeIndex: themeModeIndex));
  }
  final bridge = NativeBridge();
  return LoadedApp(
    accountStore: accountStore,
    settingsStore: settingsStore,
    bridge: bridge,
    handlers: CfImportHandlers(bridge: bridge, store: accountStore),
    multiProfileSupported: false,
  );
}

Future<void> pumpRoot(WidgetTester tester, LoadedApp loaded) async {
  await tester.pumpWidget(CfMultiApp(loader: () async => loaded));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 50));
  expect(tester.takeException(), isNull);
}

/// Drain snackbar timers (pending timers fail widget tests) and assert
/// no framework exception accumulated.
Future<void> cleanEnd(WidgetTester tester) async {
  await tester.pump(const Duration(seconds: 6));
  await tester.pumpAndSettle();
  expect(tester.takeException(), isNull);
}

Finder navTab(String label) => find.descendant(
  of: find.byType(NavigationBar),
  matching: find.text(label),
);

Finder inDialog(String text) =>
    find.descendant(of: find.byType(AlertDialog), matching: find.text(text));

Finder inSheet(String text) =>
    find.descendant(of: find.byType(BottomSheet), matching: find.text(text));

/// The page ListView's Scrollable: ancestor of every TextField-internal
/// Scrollable, so it is always the first in tree order. Never anchor
/// scrollUntilVisible on a text (ListView lazy-unloads it once scrolled
/// past cacheExtent -> StateError No element) and never use the default
/// find.byType(Scrollable) (TextFields add more -> Too many elements).
/// Both were CI run #9 failures.
Finder pageScrollable(Type pageType) => find
    .descendant(of: find.byType(pageType), matching: find.byType(Scrollable))
    .first;

/// Scroll [finder] into the viewport (building it first if lazy) and
/// settle. scrollUntilVisible alone does nothing when the target is
/// already built inside cacheExtent but offscreen, so follow with
/// ensureVisible.
Future<void> reveal(
  WidgetTester tester,
  Finder finder,
  Finder scrollable,
) async {
  await tester.scrollUntilVisible(finder, 200, scrollable: scrollable);
  await tester.ensureVisible(finder.first);
  await tester.pumpAndSettle();
}

Account fixture(String id, String name, {int sortOrder = 0}) => Account(
  id: id,
  name: name,
  colorValue: 0xFF4B67B4,
  sortOrder: sortOrder,
  createdAt: DateTime(2026),
);

/// Mock the Dart->native `cf-multi/webview` channel as succeeding and
/// record method names. Without a mock, invokeMethod gets an empty
/// reply and throws MissingPluginException (it does not return null):
/// delete-account and clear-cache confirm paths then take their
/// failure branch and the success snackbar never appears (run #10).
List<String> mockNativeWebview(WidgetTester tester) {
  final calls = <String>[];
  tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
    const MethodChannel('cf-multi/webview'),
    (call) async {
      calls.add(call.method);
      return true;
    },
  );
  addTearDown(
    () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      const MethodChannel('cf-multi/webview'),
      null,
    ),
  );
  return calls;
}

Widget pageHost(Widget page, {Brightness brightness = Brightness.light}) {
  return MaterialApp(
    locale: const Locale('zh', 'CN'),
    supportedLocales: const [Locale('zh', 'CN'), Locale('en')],
    localizationsDelegates: cfLocalizationsDelegates,
    theme: brightness == Brightness.light ? cfLightTheme : cfDarkTheme,
    home: page,
  );
}

void main() {
  testWidgets('tabs and empty states', (tester) async {
    await pumpRoot(tester, await seededLoaded());
    expect(find.text('还没有账号'), findsWidgets);

    await tester.tap(navTab('导入'));
    await tester.pumpAndSettle();
    expect(find.text('目标账号'), findsOneWidget);
    expect(find.text('先在「账号」页添加一个账号，再回来导入。'), findsOneWidget);
    expect(tester.takeException(), isNull);

    await tester.tap(navTab('设置'));
    await tester.pumpAndSettle();
    expect(find.text('控制台地址'), findsOneWidget);
    expect(find.text('User-Agent 覆盖'), findsOneWidget);
    expect(tester.takeException(), isNull);

    await tester.tap(navTab('账号'));
    await tester.pumpAndSettle();
    await cleanEnd(tester);
  });

  testWidgets('add account: validation, color, save; second via appbar', (
    tester,
  ) async {
    await pumpRoot(tester, await seededLoaded());
    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    expect(inDialog('添加账号'), findsOneWidget);

    // Empty name: inline error, dialog stays.
    await tester.tap(inDialog('添加'));
    await tester.pumpAndSettle();
    expect(find.text('请填写账号名称'), findsOneWidget);
    expect(inDialog('添加账号'), findsOneWidget);

    await tester.enterText(
      find.widgetWithText(TextField, '账号名称'),
      '主账号',
    );
    await tester.enterText(
      find.widgetWithText(TextField, '邮箱提示（可选）'),
      'a@example.com',
    );
    // Pick a color circle.
    await tester.tap(
      find
          .descendant(
            of: find.byType(AlertDialog),
            matching: find.byType(InkWell),
          )
          .at(2),
    );
    await tester.pumpAndSettle();
    await tester.tap(inDialog('添加'));
    await tester.pumpAndSettle();
    expect(find.textContaining('已添加账号：主账号'), findsOneWidget);
    expect(find.text('主账号'), findsOneWidget);
    expect(tester.takeException(), isNull);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Second account via AppBar action.
    await tester.tap(find.byTooltip('添加账号'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextField, '账号名称'),
      '客户 A',
    );
    await tester.tap(inDialog('添加'));
    await tester.pumpAndSettle();
    expect(find.text('客户 A'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('add dialog barrier and back dismissal', (tester) async {
    await pumpRoot(tester, await seededLoaded());
    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    expect(inDialog('添加账号'), findsOneWidget);
    // Barrier tap: autofocused field, no button unfocus path.
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);

    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    expect(inDialog('添加账号'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    await cleanEnd(tester);
  });

  testWidgets('search filter, no-match, clear', (tester) async {
    await pumpRoot(tester, await seededLoaded(names: ['主账号', '客户 A']));
    final search = find.byType(TextField).first;
    await tester.enterText(search, '客户');
    await tester.pumpAndSettle();
    expect(find.text('客户 A'), findsOneWidget);
    expect(find.text('主账号'), findsNothing);

    await tester.enterText(search, '不存在xyz');
    await tester.pumpAndSettle();
    expect(find.text('没有匹配的账号'), findsOneWidget);

    await tester.tap(find.byTooltip('清除搜索'));
    await tester.pumpAndSettle();
    expect(find.text('主账号'), findsOneWidget);
    expect(find.text('客户 A'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('fast switch and account card open blocked without profile', (
    tester,
  ) async {
    await pumpRoot(tester, await seededLoaded(names: ['主账号', '客户 A']));
    await tester.tap(find.byTooltip('快速切换为当前账号').first);
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换为当前账号'), findsOneWidget);
    expect(find.text('当前'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Card tap: multiProfileSupported=false must fail closed.
    await tester.tap(find.text('客户 A'));
    await tester.pumpAndSettle();
    expect(find.text('设备 WebView 不支持账号隔离'), findsOneWidget);
    await tester.tap(inDialog('知道了'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    await cleanEnd(tester);
  });

  testWidgets('account menu: every item, delete cancel and confirm', (
    tester,
  ) async {
    final nativeCalls = mockNativeWebview(tester);
    await pumpRoot(tester, await seededLoaded(names: ['主账号', '客户 A']));

    Future<void> openMenu([String name = '主账号']) async {
      await tester.tap(
        find.descendant(
          of: find.ancestor(of: find.text(name), matching: find.byType(Card)),
          matching: find.byTooltip('更多操作'),
        ),
      );
      await tester.pumpAndSettle();
      expect(inSheet('打开控制台'), findsOneWidget);
    }

    // Barrier dismiss.
    await openMenu();
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    expect(find.text('打开控制台'), findsNothing);

    // Open (blocked dialog).
    await openMenu();
    await tester.tap(inSheet('打开控制台'));
    await tester.pumpAndSettle();
    expect(find.text('设备 WebView 不支持账号隔离'), findsOneWidget);
    await tester.tap(inDialog('知道了'));
    await tester.pumpAndSettle();

    // Switch.
    await openMenu();
    await tester.tap(inSheet('快速切换为当前账号'));
    await tester.pumpAndSettle();
    expect(find.text('当前'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Edit / rename.
    await openMenu();
    await tester.tap(inSheet('重命名 / 编辑'));
    await tester.pumpAndSettle();
    expect(inDialog('编辑账号'), findsOneWidget);
    await tester.enterText(
      find.widgetWithText(TextField, '账号名称'),
      '主账号改名',
    );
    await tester.tap(inDialog('保存'));
    await tester.pumpAndSettle();
    expect(find.text('主账号改名'), findsOneWidget);

    // Reorder mode: enter, drag, finish.
    await openMenu('主账号改名');
    await tester.tap(inSheet('调整顺序'));
    await tester.pumpAndSettle();
    expect(find.text('拖动右侧手柄调整顺序，完成后点右上角对勾'), findsOneWidget);
    // Stepped drag: a one-shot tester.drag can release before the
    // reorder drag avatar is built and never trigger onReorder.
    final gesture = await tester.startGesture(
      tester.getCenter(find.byIcon(Icons.drag_handle).first),
    );
    // Hold so the drag recognizer wins the arena, then move well past
    // one card height in small steps (CI run 11: 7x20px never swapped).
    await tester.pump(const Duration(milliseconds: 600));
    for (var i = 0; i < 16; i++) {
      await gesture.moveBy(const Offset(0, 15));
      await tester.pump(const Duration(milliseconds: 50));
    }
    await tester.pump(const Duration(milliseconds: 300));
    await gesture.up();
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    // First card dragged below the second: order really swapped.
    expect(
      tester.getTopLeft(find.text('客户 A')).dy,
      lessThan(tester.getTopLeft(find.text('主账号改名')).dy),
    );
    await tester.tap(find.byTooltip('完成排序'));
    await tester.pumpAndSettle();
    // Both accounts survive reorder (subset-writeback regression).
    expect(find.text('主账号改名'), findsOneWidget);
    expect(find.text('客户 A'), findsOneWidget);

    // Delete: cancel first.
    await openMenu('主账号改名');
    await tester.tap(inSheet('删除账号'));
    await tester.pumpAndSettle();
    expect(inDialog('删除账号'), findsOneWidget);
    await tester.tap(inDialog('取消'));
    await tester.pumpAndSettle();
    expect(find.text('主账号改名'), findsOneWidget);
    expect(nativeCalls, isNot(contains('deleteProfile')));

    // Delete: confirm.
    await openMenu('主账号改名');
    await tester.tap(inSheet('删除账号'));
    await tester.pumpAndSettle();
    await tester.tap(inDialog('删除'));
    await tester.pumpAndSettle();
    expect(nativeCalls, contains('deleteProfile'));
    expect(find.text('已删除账号：主账号改名'), findsOneWidget);
    expect(find.text('主账号改名'), findsNothing);
    expect(find.text('客户 A'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('searching hides reorder entry (subset writeback guard)', (
    tester,
  ) async {
    await pumpRoot(tester, await seededLoaded(names: ['主账号', '客户 A']));
    await tester.enterText(find.byType(TextField).first, '主');
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('更多操作').first);
    await tester.pumpAndSettle();
    expect(find.text('打开控制台'), findsOneWidget);
    expect(find.text('调整顺序'), findsNothing);
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    await cleanEnd(tester);
  });

  testWidgets('settings: dashboard url validation and save', (tester) async {
    await pumpRoot(tester, await seededLoaded());
    await tester.tap(navTab('设置'));
    await tester.pumpAndSettle();

    await tester.tap(find.text('控制台地址'));
    await tester.pumpAndSettle();
    final field = find.descendant(
      of: find.byType(AlertDialog),
      matching: find.byType(TextField),
    );
    await tester.enterText(field, 'https://example.com/');
    await tester.tap(inDialog('保存'));
    await tester.pumpAndSettle();
    expect(find.text('只允许 https 的 cloudflare.com 域名地址'), findsOneWidget);
    expect(inDialog('控制台地址'), findsOneWidget);

    await tester.enterText(field, '   ');
    await tester.tap(inDialog('保存'));
    await tester.pumpAndSettle();
    expect(find.text('不能为空'), findsOneWidget);

    await tester.enterText(field, 'https://dash.cloudflare.com/login');
    await tester.tap(inDialog('保存'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(find.text('https://dash.cloudflare.com/login'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('settings: UA save, cancel, barrier; theme three ways', (
    tester,
  ) async {
    await pumpRoot(tester, await seededLoaded());
    await tester.tap(navTab('设置'));
    await tester.pumpAndSettle();

    await tester.tap(find.text('User-Agent 覆盖'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.descendant(
        of: find.byType(AlertDialog),
        matching: find.byType(TextField),
      ),
      'MyUA/1.0',
    );
    await tester.tap(inDialog('保存'));
    await tester.pumpAndSettle();
    expect(find.text('MyUA/1.0'), findsOneWidget);

    // Cancel keeps value.
    await tester.tap(find.text('User-Agent 覆盖'));
    await tester.pumpAndSettle();
    await tester.tap(inDialog('取消'));
    await tester.pumpAndSettle();
    expect(find.text('MyUA/1.0'), findsOneWidget);

    // Barrier dismissal.
    await tester.tap(find.text('User-Agent 覆盖'));
    await tester.pumpAndSettle();
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);

    for (final label in ['浅色', '深色', '跟随系统']) {
      await tester.tap(find.text(label));
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    }
    await cleanEnd(tester);
  });

  testWidgets('settings: clear cache cancel/confirm, about dialog', (
    tester,
  ) async {
    final nativeCalls = mockNativeWebview(tester);
    await pumpRoot(tester, await seededLoaded(names: ['主账号']));
    await tester.tap(navTab('设置'));
    await tester.pumpAndSettle();

    await reveal(
      tester,
      find.text('清除网页缓存'),
      pageScrollable(SettingsPage),
    );
    await tester.tap(find.text('清除网页缓存'));
    await tester.pumpAndSettle();
    expect(inDialog('清除网页缓存'), findsOneWidget);
    await tester.tap(inDialog('取消'));
    await tester.pumpAndSettle();
    expect(nativeCalls, isNot(contains('clearCache')));

    await tester.tap(find.text('清除网页缓存'));
    await tester.pumpAndSettle();
    await tester.tap(inDialog('清除'));
    await tester.pumpAndSettle();
    expect(nativeCalls, contains('clearCache'));
    expect(find.text('网页缓存已清除'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await reveal(tester, find.text('说明'), pageScrollable(SettingsPage));
    expect(find.text('版本 0.1.11'), findsOneWidget);
    await tester.tap(find.text('说明'));
    await tester.pumpAndSettle();
    expect(find.byType(AboutDialog), findsOneWidget);
    // Legalese only exists inside the dialog (the row subtitle also
    // contains 非 Cloudflare 官方应用, which made the old assert a
    // false positive that hid a missed tap until 关闭 threw).
    expect(
      find.textContaining('Cloudflare 为 Cloudflare, Inc. 的商标'),
      findsOneWidget,
    );
    await tester.tap(
      find.descendant(
        of: find.byType(AboutDialog),
        matching: find.text('关闭'),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.byType(AboutDialog), findsNothing);
    await cleanEnd(tester);
  });

  testWidgets('import via root: route cards, empty validations, clipboard', (
    tester,
  ) async {
    String? clipboardText;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.getData') {
          return clipboardText == null ? null : {'text': clipboardText};
        }
        if (call.method == 'Clipboard.setData') return null;
        return null;
      },
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        null,
      ),
    );

    await pumpRoot(tester, await seededLoaded(names: ['主账号']));
    await tester.tap(navTab('导入'));
    await tester.pumpAndSettle();

    // WebView login route -> blocked dialog (no MULTI_PROFILE).
    await tester.tap(find.text('打开控制台登录'));
    await tester.pumpAndSettle();
    expect(find.text('设备 WebView 不支持账号隔离'), findsOneWidget);
    await tester.tap(inDialog('知道了'));
    await tester.pumpAndSettle();

    // Token route: empty validation.
    await tester.tap(find.text('API Token 预填'));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('验证并预填'), pageScrollable(ImportPage));
    await tester.tap(find.text('验证并预填'));
    await tester.pumpAndSettle();
    expect(find.text('请先粘贴 API Token'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Cookie route: empty validation, paste empty, paste header, detect.
    await reveal(tester, find.text('Cookie 导入'), pageScrollable(ImportPage));
    await tester.tap(find.text('Cookie 导入'));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('导入 Cookie'), pageScrollable(ImportPage));
    await tester.tap(find.text('导入 Cookie'));
    await tester.pumpAndSettle();
    expect(find.text('请先粘贴 Cookie 内容'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await reveal(tester, find.text('从剪贴板粘贴'), pageScrollable(ImportPage));
    await tester.tap(find.text('从剪贴板粘贴'));
    await tester.pumpAndSettle();
    expect(find.text('剪贴板里没有文本'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    clipboardText = 'a=b; c=d';
    await tester.tap(find.text('从剪贴板粘贴'));
    await tester.pumpAndSettle();
    expect(find.text('识别为：Header'), findsOneWidget);

    // Format segments.
    for (final label in ['JSON', 'Netscape', 'Header', '自动识别']) {
      await tester.tap(
        find.descendant(
          of: find.byType(SegmentedButton<CookieFormat>),
          matching: find.text(label),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    }

    // Metadata route: short passphrase, empty payload.
    await reveal(tester, find.text('元数据导入 / 导出'), pageScrollable(ImportPage));
    await tester.tap(find.text('元数据导入 / 导出'));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('加密导出并复制'), pageScrollable(ImportPage));
    await tester.tap(find.text('加密导出并复制'));
    await tester.pumpAndSettle();
    expect(find.text('导出口令至少 12 位'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await reveal(tester, find.text('解密并导入'), pageScrollable(ImportPage));
    await tester.tap(find.text('解密并导入'));
    await tester.pumpAndSettle();
    expect(find.text('请先粘贴待导入的元数据'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('import page fake handlers: full submit paths', (tester) async {
    String? clipboardWritten;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.setData') {
          clipboardWritten =
              (call.arguments as Map)['text'] as String?;
        }
        return null;
      },
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        null,
      ),
    );

    final store = InMemoryAccountStore([
      fixture('a1', '主账号'),
      fixture('a2', '客户 A', sortOrder: 1),
    ]);
    final calls = <String>[];
    await tester.pumpWidget(
      pageHost(
        ImportPage(
          store: store,
          onWebLogin: (a) => calls.add('web:${a.id}'),
          onApplyToken: (a, token) async => calls.add('token:${a.id}'),
          onApplyCookies: (a, raw, format) async =>
              calls.add('cookie:${a.id}:${format.name}'),
          onExportMetadata: (pass) async => 'ENVELOPE',
          onImportMetadata: (payload, pass) async =>
              calls.add('import:$payload'),
        ),
      ),
    );
    await tester.pumpAndSettle();

    // Dropdown switch target account.
    await tester.tap(find.byType(DropdownButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(
      find
          .descendant(
            of: find.byType(DropdownMenuItem<String>),
            matching: find.text('客户 A'),
          )
          .last,
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('打开控制台登录'));
    await tester.pumpAndSettle();
    expect(calls, contains('web:a2'));

    // Token: show/hide, submit clears.
    await tester.tap(find.text('API Token 预填'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextField, 'API Token'),
      'secret-token',
    );
    await tester.tap(find.byTooltip('显示'));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('隐藏'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('验证并预填'));
    await tester.pumpAndSettle();
    expect(calls, contains('token:a2'));
    expect(find.textContaining('验证并预填'), findsWidgets);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Cookie: type header, debounce detect, submit.
    await reveal(tester, find.text('Cookie 导入'), pageScrollable(ImportPage));
    await tester.tap(find.text('Cookie 导入'));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('导入 Cookie'), pageScrollable(ImportPage));
    await tester.enterText(
      find.widgetWithText(TextField, 'Cookie 内容'),
      'x=y; z=w',
    );
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pumpAndSettle();
    expect(find.text('识别为：Header'), findsOneWidget);
    await tester.tap(find.text('导入 Cookie'));
    await tester.pumpAndSettle();
    expect(calls, contains('cookie:a2:header'));
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Metadata export + import confirm cancel, then confirm.
    await reveal(tester, find.text('元数据导入 / 导出'), pageScrollable(ImportPage));
    await tester.tap(find.text('元数据导入 / 导出'));
    await tester.pumpAndSettle();
    await reveal(tester, find.text('加密导出并复制'), pageScrollable(ImportPage));
    await tester.enterText(
      find.widgetWithText(TextField, '导出口令'),
      'long-passphrase-1',
    );
    await tester.tap(find.text('加密导出并复制'));
    await tester.pumpAndSettle();
    expect(clipboardWritten, 'ENVELOPE');
    expect(find.text('加密元数据已复制到剪贴板'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await reveal(tester, find.text('解密并导入'), pageScrollable(ImportPage));
    await tester.enterText(
      find.widgetWithText(TextField, '待导入的元数据'),
      'PAYLOAD',
    );
    await tester.enterText(
      find.widgetWithText(TextField, '导入口令'),
      'long-passphrase-1',
    );
    await tester.tap(find.text('解密并导入'));
    await tester.pumpAndSettle();
    expect(find.text('导入将替换全部账号'), findsOneWidget);
    await tester.tap(inDialog('取消'));
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.startsWith('import:')), isEmpty);

    // Passphrase was cleared on cancel; re-enter and confirm.
    await tester.enterText(
      find.widgetWithText(TextField, '导入口令'),
      'long-passphrase-1',
    );
    await tester.tap(find.text('解密并导入'));
    await tester.pumpAndSettle();
    await tester.tap(inDialog('确定导入'));
    await tester.pumpAndSettle();
    expect(calls, contains('import:PAYLOAD'));
    expect(find.text('元数据导入完成'), findsOneWidget);
    await cleanEnd(tester);
  });

  testWidgets('dashboard degraded host: all controls', (tester) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.linux;
    addTearDown(() => debugDefaultTargetPlatformOverride = null);
    String? clipboardWritten;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.setData') {
          clipboardWritten = (call.arguments as Map)['text'] as String?;
        }
        return null;
      },
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        null,
      ),
    );

    final store = InMemoryAccountStore([
      fixture('a1', '主账号'),
      fixture('a2', '客户 A', sortOrder: 1),
    ]);
    var cleared = 0;
    await tester.pumpWidget(
      pageHost(
        DashboardPage(
          store: store,
          account: fixture('a1', '主账号'),
          dashboardUrl: 'https://dash.cloudflare.com/',
          onClearAccountData: (a) async => cleared++,
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('WebView 宿主占位'), findsOneWidget);
    expect(find.text('主账号'), findsOneWidget);

    // Back/forward disabled initially; refresh reports degraded.
    await tester.tap(find.byTooltip('刷新'));
    await tester.pumpAndSettle();
    expect(find.text('当前平台尚未接入原生 WebView，操作未执行'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Address submit: invalid then valid.
    final address = find.byType(TextField);
    await tester.enterText(address, '://bad');
    await tester.testTextInput.receiveAction(TextInputAction.go);
    await tester.pumpAndSettle();
    expect(find.text('地址格式不正确'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await tester.enterText(address, 'dash.cloudflare.com/login');
    await tester.testTextInput.receiveAction(TextInputAction.go);
    await tester.pumpAndSettle();
    expect(find.textContaining('https://dash.cloudflare.com/login'), findsWidgets);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Menu: copy url, home, clear cancel, clear confirm.
    await tester.tap(find.byTooltip('更多操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('复制当前地址'));
    await tester.pumpAndSettle();
    expect(clipboardWritten, 'https://dash.cloudflare.com/login');
    expect(find.text('已复制当前地址'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('更多操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('回到控制台首页'));
    await tester.pumpAndSettle();
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('更多操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('清除此账号数据'));
    await tester.pumpAndSettle();
    expect(inDialog('清除此账号数据'), findsOneWidget);
    await tester.tap(inDialog('取消'));
    await tester.pumpAndSettle();
    expect(cleared, 0);

    await tester.tap(find.byTooltip('更多操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('清除此账号数据'));
    await tester.pumpAndSettle();
    await tester.tap(inDialog('清除'));
    await tester.pumpAndSettle();
    expect(cleared, 1);
    expect(find.textContaining('已清除账号数据'), findsOneWidget);
    await tester.pump(const Duration(seconds: 6));
    await tester.pumpAndSettle();

    // Switcher: current is no-op, other switches.
    await tester.tap(find.byTooltip('切换账号'));
    await tester.pumpAndSettle();
    expect(find.text('切换账号'), findsWidgets);
    await tester.tap(inSheet('主账号'));
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换到账号'), findsNothing);

    await tester.tap(find.byTooltip('切换账号'));
    await tester.pumpAndSettle();
    await tester.tap(inSheet('客户 A'));
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换到账号：客户 A'), findsOneWidget);
    expect(store.activeAccountId, 'a2');
    await cleanEnd(tester);
    // Reset inside the body: _verifyInvariants runs before addTearDown,
    // so a tearDown-only reset fails the test with 'foundation debug
    // variable was changed by the test' (run #10, both dashboard cases).
    debugDefaultTargetPlatformOverride = null;
  });

  testWidgets('dashboard native callbacks + system back walks history', (
    tester,
  ) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.linux;
    addTearDown(() => debugDefaultTargetPlatformOverride = null);
    final store = InMemoryAccountStore([fixture('a1', '主账号')]);
    await tester.pumpWidget(
      pageHost(
        DashboardPage(
          store: store,
          account: fixture('a1', '主账号'),
          dashboardUrl: 'https://dash.cloudflare.com/',
        ),
      ),
    );
    await tester.pumpAndSettle();

    Future<void> nativeCall(String method, Map<String, Object?> args) async {
      await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
        'cf-multi/webview',
        const StandardMethodCodec().encodeMethodCall(
          MethodCall(method, args),
        ),
        (_) {},
      );
      await tester.pumpAndSettle();
    }

    // Wrong-account events are dropped.
    await nativeCall('onTitleChanged', {'accountId': 'other', 'title': '串话'});
    expect(find.text('串话'), findsNothing);

    await nativeCall('onTitleChanged', {'accountId': 'a1', 'title': 'Cloudflare'});
    expect(find.text('Cloudflare'), findsOneWidget);

    await nativeCall('onProgress', {'accountId': 'a1', 'progress': 0.5});
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    await nativeCall('onProgress', {'accountId': 'a1', 'progress': 1.0});
    expect(find.byType(LinearProgressIndicator), findsNothing);

    await nativeCall('onUrlChanged', {
      'accountId': 'a1',
      'url': 'https://dash.cloudflare.com/zones',
      'canGoBack': true,
      'canGoForward': false,
    });
    // System back now walks WebView history instead of leaving.
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.text('WebView 宿主占位'), findsOneWidget);
    expect(find.text('当前平台尚未接入原生 WebView，操作未执行'), findsOneWidget);

    await nativeCall('onLoginState', {'accountId': 'a1', 'state': 'loggedIn'});
    expect(store.byId('a1')!.loginState, LoginState.loggedIn);
    await cleanEnd(tester);
    // Reset inside the body: _verifyInvariants runs before addTearDown,
    // so a tearDown-only reset fails the test with 'foundation debug
    // variable was changed by the test' (run #10, both dashboard cases).
    debugDefaultTargetPlatformOverride = null;
  });

  testWidgets('small screen, landscape, large text, dark theme', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(320, 568);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.reset);
    await pumpRoot(
      tester,
      await seededLoaded(names: ['主账号', '客户 A'], themeModeIndex: 2),
    );
    expect(tester.takeException(), isNull);
    await tester.tap(navTab('导入'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await tester.tap(navTab('设置'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);

    // Landscape.
    tester.view.physicalSize = const Size(800, 360);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await tester.tap(navTab('账号'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);

    // Large text scale.
    tester.platformDispatcher.textScaleFactorTestValue = 2.0;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await cleanEnd(tester);
  });

  testWidgets('long account name renders without overflow', (tester) async {
    await pumpRoot(
      tester,
      await seededLoaded(names: ['这是一个非常非常长的账号名称用来测试溢出处理是否正确无误啊啊啊啊']),
    );
    expect(tester.takeException(), isNull);
    await tester.tap(find.byTooltip('更多操作').first);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    await cleanEnd(tester);
  });
}
