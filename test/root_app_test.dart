// Root-structure regression tests. NOTE (postmortem 2026-12-31): the
// v0.1.5/v0.1.6 '_dependents.isEmpty' device red screens were NOT
// caused by swapping MaterialApps — that was a misdiagnosis. The cause
// was autofocused dialog TextFields popping without unfocus (see the
// cancel-path test below and test/path_coverage_test.dart). These
// tests keep the single-MaterialApp structure honest; they would have
// passed before and after that refactor and must not be cited as the
// red-screen gate.
import 'dart:async';

import 'package:cf_multi/core/account_store.dart' as core;
import 'package:cf_multi/main.dart';
import 'package:cf_multi/native_bridge.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

LoadedApp fakeLoadedApp() {
  final kv = core.InMemoryKvStore();
  final accountStore = PersistentAccountStore(
    coreStore: core.AccountStore(kv: kv),
    kv: kv,
  );
  final bridge = NativeBridge();
  return LoadedApp(
    accountStore: accountStore,
    settingsStore: PersistentSettingsStore(kv: kv),
    bridge: bridge,
    handlers: CfImportHandlers(bridge: bridge, store: accountStore),
    multiProfileSupported: false,
  );
}

void main() {
  testWidgets('loading -> loaded keeps one MaterialApp, no exception',
      (tester) async {
    final completer = Completer<LoadedApp>();
    await tester.pumpWidget(CfMultiApp(loader: () => completer.future));
    await tester.pump();
    expect(find.byType(MaterialApp), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    expect(tester.takeException(), isNull);

    completer.complete(fakeLoadedApp());
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(tester.takeException(), isNull);
    expect(find.byType(MaterialApp), findsOneWidget);
    expect(find.byType(NavigationBar), findsOneWidget);
    expect(find.text('账号'), findsWidgets);
  });

  testWidgets('loading -> error -> retry -> loaded, no exception',
      (tester) async {
    var attempts = 0;
    Future<LoadedApp> flakyLoader() async {
      attempts++;
      if (attempts == 1) {
        throw const FormatException('stored data is corrupt');
      }
      return fakeLoadedApp();
    }

    await tester.pumpWidget(CfMultiApp(loader: flakyLoader));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(tester.takeException(), isNull);
    expect(find.byType(MaterialApp), findsOneWidget);
    expect(find.text('无法安全启动'), findsOneWidget);

    await tester.tap(find.text('重试'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(tester.takeException(), isNull);
    expect(find.byType(MaterialApp), findsOneWidget);
    expect(find.byType(NavigationBar), findsOneWidget);
    expect(attempts, 2);
  });

  // Device repro v0.1.6: Settings -> User-Agent -> 取消 and
  // 账号 -> 添加账号 -> 取消 both red-screened '_dependents.isEmpty'
  // (autofocused TextField focus teardown racing the dialog pop).
  testWidgets('text dialog cancel paths, no exception', (tester) async {
    await tester.pumpWidget(
      CfMultiApp(loader: () async => fakeLoadedApp()),
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(tester.takeException(), isNull);

    // Add-account dialog -> cancel.
    await tester.tap(
      find.descendant(
        of: find.byType(FloatingActionButton),
        matching: find.text('添加账号'),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('账号名称'), findsOneWidget);
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(find.text('账号名称'), findsNothing);

    // Settings User-Agent dialog -> cancel.
    await tester.tap(
      find.descendant(
        of: find.byType(NavigationBar),
        matching: find.text('设置'),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('User-Agent 覆盖'));
    await tester.pumpAndSettle();
    expect(find.text('留空使用默认值'), findsOneWidget);
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(find.text('留空使用默认值'), findsNothing);
  });
}
