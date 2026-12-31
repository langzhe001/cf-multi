// Regression guard for the v0.1.2 device red screen: locale zh-CN was
// declared without flutter_localizations delegates, so AppBar, TextField
// and NavigationBar threw "No MaterialLocalizations found" at runtime
// while analyze and the core suites stayed green.
import 'package:cf_multi/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  testWidgets('zh-CN MaterialApp provides MaterialLocalizations',
      (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        locale: Locale('zh', 'CN'),
        supportedLocales: [Locale('zh', 'CN'), Locale('en')],
        localizationsDelegates: cfLocalizationsDelegates,
        home: Scaffold(
          appBar: AppBar(title: const Text('CF Multi')),
          body: const TextField(),
          bottomNavigationBar: const NavigationBar(
            destinations: [
              NavigationDestination(icon: Icon(Icons.people), label: '账号'),
              NavigationDestination(
                  icon: Icon(Icons.settings), label: '设置'),
            ],
          ),
        ),
      ),
    );
    await tester.pump();
    expect(tester.takeException(), isNull);
    expect(find.byType(TextField), findsOneWidget);
    expect(find.byType(NavigationBar), findsOneWidget);
  });
}
