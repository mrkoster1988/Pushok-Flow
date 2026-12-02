import 'dart:io';

import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pushok_flow/main.dart';
import 'flow_navigation_helper.dart';

void main() {
  testWidgets('Pushok Flow shows the home screen', (tester) async {
    await tester.pumpWidget(const PushokFlowApp());
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 900));
    expect(find.textContaining('Pushok Flow'), findsWidgets);
    expect(find.byType(Scaffold), findsOneWidget);
    expect(find.text('Умный маршрут'), findsNothing);
    expect(find.text('Профиль подключения'), findsNothing);
    expect(find.byKey(const Key('configure_wireguard_profile')), findsNothing);
    expect(find.byKey(const Key('tunnel_diagnostics_card')), findsNothing);
    expect(find.byKey(const Key('connection_error')), findsNothing);
    expect(find.text('Твой интернет. Твои правила.'), findsNothing);
    expect(find.text('трафик'), findsNothing);
    expect(find.byKey(const Key('flow_settings_button')), findsOneWidget);
    expect(find.byType(NavigationBar), findsNothing);
    expect(find.byKey(const Key('home_authorize_button')), findsNothing);
    expect(find.byKey(const Key('home_selected_server')), findsNothing);
    expect(find.byKey(const Key('pushok_connect_button')), findsOneWidget);
    expect(tester.binding.transientCallbackCount, greaterThan(0));
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    expect(tester.binding.transientCallbackCount, 0);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump(const Duration(milliseconds: 100));
    expect(tester.binding.transientCallbackCount, greaterThan(0));
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
    expect(tester.binding.transientCallbackCount, 0);
  });

  testWidgets('Home fits the connection button between its anchored sections', (tester) async {
    addTearDown(() => tester.binding.setSurfaceSize(null));
    double? previousDiameter;
    for (final height in [780.0, 420.0]) {
      await tester.binding.setSurfaceSize(Size(360, height));
      await tester.pumpWidget(const PushokFlowApp(animationsEnabled: false));
      await tester.pumpAndSettle();
      final home = tester.getRect(find.byKey(const Key('flow_home_screen')));
      final mascot = tester.getRect(find.byKey(const Key('pushok_mascot')));
      final button = tester.getRect(find.byKey(const Key('pushok_connect_button')));
      final footer = tester.getRect(find.byKey(const Key('home_status_panel')));
      expect(mascot.top, closeTo(home.top, 1));
      expect(footer.bottom, closeTo(home.bottom, 1));
      expect(button.top, greaterThanOrEqualTo(mascot.bottom));
      expect(button.bottom, lessThanOrEqualTo(footer.top));
      expect(button.width, closeTo(button.height, 1));
      if (previousDiameter != null) expect(button.height, lessThan(previousDiameter));
      previousDiameter = button.height;
      expect(tester.takeException(), isNull);
    }
    await tester.tap(find.byKey(const Key('flow_settings_button')));
    await tester.pumpAndSettle();
    expect(find.text('IP и трафик'), findsNothing);
    expect(find.text('Pushok ИИ'), findsNothing);
    final help = find.byKey(const Key('settings_help'));
    await tester.scrollUntilVisible(help, 120, scrollable: find.byType(Scrollable).first);
    expect(tester.getTopLeft(help).dy, greaterThan(
        tester.getTopLeft(find.byKey(const Key('settings_profile'))).dy));
  });

  for (final size in [const Size(360, 640), const Size(390, 844)]) {
    testWidgets('All navigation screens render at $size', (tester) async {
      await tester.binding.setSurfaceSize(size);
      addTearDown(() => tester.binding.setSurfaceSize(null));
      await tester.pumpWidget(const PushokFlowApp(animationsEnabled: false));
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('pushok_connect_button')), findsOneWidget);
      expect(find.byKey(const Key('pushok_mascot')), findsOneWidget);
      expect(tester.takeException(), isNull);

      const screens = {
        'Маршруты': 'Приложения без туннеля',
        'Серверы': 'Профили подключения',
        'Профиль': 'Аккаунт Pushok',
        'Главная': 'Подключить',
      };
      for (final screen in screens.entries) {
        await flowNavigate(tester, screen.key);
        await tester.pumpAndSettle();
        expect(find.text(screen.value), findsOneWidget);
        expect(tester.takeException(), isNull);
      }

      await flowNavigate(tester, 'Справка');
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('flow_help_screen')), findsOneWidget);
      await tester.tap(find.byKey(const Key('open_app_information')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('app_information_sheet')), findsOneWidget);
      final packageVersion = RegExp(r'^version:\s*(\d+\.\d+\.\d+)\+\d+\s*$',
          multiLine: true).firstMatch(File('pubspec.yaml').readAsStringSync());
      expect(packageVersion, isNotNull, reason: 'The app version must match the package metadata.');
      expect(tester.widget<Text>(find.byKey(const Key('app_information_version'))).data,
          contains(packageVersion!.group(1)!));
      final close = find.byKey(const Key('close_app_information'));
      expect(close.hitTestable(), findsOneWidget);
      await tester.tap(close);
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('app_information_sheet')), findsNothing);
      expect(find.byKey(const Key('tunnel_diagnostics_card')), findsNothing);
      await flowNavigate(tester, 'Главная');
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('pushok_connect_button')).hitTestable(), findsOneWidget);
      expect(tester.takeException(), isNull);

      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump();
      expect(tester.takeException(), isNull);
    });
  }
}
