// flutter_test entry point driving the plain-Dart check suites.
// The suites themselves stay runnable without Flutter:
//   dart test/core_test.dart && dart test/adapter_test.dart
import 'package:flutter_test/flutter_test.dart';

import 'adapter_test.dart' as adapter;
import 'core_test.dart' as core;

void main() {
  test('core suite (account store / cookie / token / export)', () async {
    expect(await core.runCoreTests(), 0, reason: 'core checks must all pass');
  });

  test('adapter suite (UI<->core mapping / import helpers)', () async {
    expect(
      await adapter.runAdapterTests(),
      0,
      reason: 'adapter checks must all pass',
    );
  });
}
