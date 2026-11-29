import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:pushok_flow/ui/tunnel_internet_check.dart';

const _channel = MethodChannel('shop.pushok.flow/app_routes');

Widget _screen() => const MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: TunnelInternetCheck())),
    );

Future<void> _check(WidgetTester tester) async {
  await tester.pumpWidget(_screen());
  await tester.tap(find.text('Проверить интернет через туннель'));
  await tester.pumpAndSettle();
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  tearDown(() => messenger.setMockMethodCallHandler(_channel, null));

  testWidgets('An unavailable probe service is distinct from a failed VPN path', (tester) async {
    MethodCall? support;
    messenger.setMockMethodCallHandler(_channel, (call) async {
      if (call.method == 'checkTunnelInternet') return 'service';
      if (call.method == 'openInternetCheckSupport') support = call;
      return null;
    });
    await _check(tester);
    expect(find.text('Проверка временно недоступна'), findsOneWidget);
    expect(find.text('Сайт через VPN доступен'), findsNothing);
    expect(find.text('Сайт через VPN недоступен'), findsNothing);
    await tester.tap(find.text('Проверка временно недоступна'));
    await tester.pumpAndSettle();
    expect(find.text('Сервис проверки ответил, но результат получить не удалось. Повторите позже.'), findsOneWidget);
    expect(find.text('Включите Flow и повторите проверку.'), findsNothing);
    await tester.tap(find.text('Обсудить результат с Пушком'));
    await tester.pumpAndSettle();
    expect(support?.method, 'openInternetCheckSupport');
    final arguments = support?.arguments as Map;
    expect(arguments.keys, unorderedEquals(['code', 'epoch']));
    expect(arguments['code'], 'service');
    expect(arguments['epoch'], isA<int>());
    expect(arguments['epoch'], greaterThan(0));
  });

  for (final entry in <Object?>[null, 'PRIVATE_NATIVE_DETAIL', 'service ', 429,
    {'status': 'service', 'detail': 'PRIVATE_NATIVE_DETAIL'}].asMap().entries) {
    testWidgets('Malformed result ${entry.key} cannot become service evidence or support detail', (tester) async {
      MethodCall? support;
      messenger.setMockMethodCallHandler(_channel, (call) async {
        if (call.method == 'checkTunnelInternet') return entry.value;
        support = call;
        return null;
      });
      await _check(tester);
      expect(find.text('Маршрут через Flow не подтверждён'), findsOneWidget);
      expect(find.text('Проверка временно недоступна'), findsNothing);
      expect(find.textContaining('PRIVATE_NATIVE_DETAIL'), findsNothing);
      await tester.tap(find.text('Маршрут через Flow не подтверждён'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Обсудить результат с Пушком'));
      await tester.pumpAndSettle();
      expect((support?.arguments as Map)['code'], 'unknown');
    });
  }

  testWidgets('A new check clears an old service result and ignores completion after disposal', (tester) async {
    final pending = Completer<String>();
    var calls = 0;
    messenger.setMockMethodCallHandler(_channel, (call) async {
      expect(call.method, 'checkTunnelInternet');
      calls++;
      return calls == 1 ? 'service' : pending.future;
    });
    await _check(tester);
    expect(find.text('Проверка временно недоступна'), findsOneWidget);
    await tester.tap(find.text('Проверить интернет через туннель'));
    await tester.pump();
    expect(find.text('Проверяем связь…'), findsOneWidget);
    expect(find.text('Проверка временно недоступна'), findsNothing);
    await tester.pumpWidget(const SizedBox());
    pending.complete('service');
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });
}
