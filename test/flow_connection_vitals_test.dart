import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:pushok_flow/design/pushok_theme.dart';
import 'package:pushok_flow/platform/subscriptions.dart';
import 'package:pushok_flow/platform/tunnel_diagnostics.dart';
import 'package:pushok_flow/platform/wireguard_profiles.dart';
import 'package:pushok_flow/ui/flow_connection_vitals.dart';

const subscriptionId = '10000000-0000-4000-8000-000000000002';

SubscriptionStatus _lease(String state, int expiresAt) =>
    SubscriptionStatus.fromPlatform({
      'subscriptions': [
        {
          'id': subscriptionId,
          'name': 'Моё подключение',
          'host': 'pushok.shop',
          'profileCount': state == 'active' ? 1 : 0,
          'updatedAt': expiresAt - 3600000,
          'expiresAt': expiresAt,
          'format': 'wireguard-v1',
          'state': state,
        }
      ],
      'automaticUpdatesEnabled': true,
      'shopAutoSyncEnabled': false,
      'shopSyncState': state,
      'busy': false,
      'errorCode': null,
      'refreshErrors': <String, String>{},
    });

Widget _screen(SubscriptionStatus lease, {
  TunnelDiagnostics diagnostics = const TunnelDiagnostics.unavailable(),
  bool diagnosticsCurrent = false,
  bool confirmedConnected = false,
  int? latencyMs,
  bool connecting = false,
  bool nativeBusy = false,
  TunnelRecovery recovery = TunnelRecovery.none,
}) => MaterialApp(
      home: Scaffold(
        body: FlowConnectionVitals(
          selected: const WireGuardProfileSummary(
              id: '10000000-0000-4000-8000-000000000003',
              name: 'Pushok WireGuard',
              subscriptionId: subscriptionId,
              subscriptionName: 'Моё подключение'),
          selectionCurrent: true,
          subscriptions: lease,
          diagnostics: diagnostics,
          diagnosticsCurrent: diagnosticsCurrent,
          confirmedConnected: confirmedConnected,
          latencyMs: latencyMs,
          connecting: connecting,
          nativeBusy: nativeBusy,
          ownsTunnel: diagnostics.ownsTunnel,
          recovery: recovery,
          isAndroid: true,
        ),
      ),
    );

void main() {
  testWidgets('TCP latency is named accurately and requires a current active tunnel', (tester) async {
    const active = TunnelDiagnostics(isKnown: true, connected: true);
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: active, diagnosticsCurrent: true, confirmedConnected: true,
      latencyMs: 42));
    expect(find.text('Отклик'), findsOneWidget);
    expect(find.text('Пинг'), findsNothing);
    expect(find.text('42 мс'), findsOneWidget);

    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: active, confirmedConnected: true, latencyMs: 42));
    expect(find.text('42 мс'), findsNothing);

    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: active, diagnosticsCurrent: true, latencyMs: 42));
    expect(find.text('42 мс'), findsNothing);
  });

  for (final mode in ['connecting', 'busy', 'recovery', 'invalid']) {
    testWidgets('Latency is hidden while $mode even if the caller retains a value', (tester) async {
      await tester.pumpWidget(_screen(_lease('active', 4102444800000),
        diagnostics: const TunnelDiagnostics(isKnown: true, connected: true),
        diagnosticsCurrent: true, confirmedConnected: true,
        latencyMs: mode == 'invalid' ? -1 : 42,
        connecting: mode == 'connecting', nativeBusy: mode == 'busy',
        recovery: mode == 'recovery' ? TunnelRecovery.reconnecting : TunnelRecovery.none));
      expect(find.text('42 мс'), findsNothing);
      expect(find.text('-1 мс'), findsNothing);
      expect(find.text('0 мс'), findsNothing);
    });
  }

  testWidgets('A caller cannot display latency without tunnel ownership', (tester) async {
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: const TunnelDiagnostics(isKnown: true, connected: true,
        ownsTunnel: false), diagnosticsCurrent: true, confirmedConnected: true,
      latencyMs: 42));
    expect(find.text('42 мс'), findsNothing);
    expect(find.text('0 мс'), findsNothing);
  });

  testWidgets('An unguarded failed tunnel is retained and automatic handover is explained', (tester) async {
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: const TunnelDiagnostics(isKnown: true, connected: true,
        managedRecovery: 'guard_required'), diagnosticsCurrent: true, confirmedConnected: true));
    expect(find.text('Связь не подтверждена'), findsOneWidget);
    expect(find.byKey(const Key('managed_recovery_notice')), findsOneWidget);
    expect(find.textContaining('Системная защита'), findsOneWidget);
    expect(find.text('Статус: отключено'), findsNothing);
    expect(find.text('Подключено'), findsNothing);
  });
  testWidgets('A busy probe service is a neutral notice while the tunnel stays enabled', (tester) async {
    const diagnostics = TunnelDiagnostics(isKnown: true, connected: true,
        managedRecovery: 'probe_unavailable');
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: diagnostics, diagnosticsCurrent: true, confirmedConnected: true));
    expect(find.text('Туннель включён'), findsOneWidget);
    expect(find.text('Связь не подтверждена'), findsNothing);
    expect(find.text('Статус: отключено'), findsNothing);
    final notice = tester.widget<Text>(find.byKey(const Key('managed_recovery_notice')));
    expect(notice.data, 'Проверка связи временно недоступна. Повторим её автоматически.');
    expect(notice.style?.color, PushokPalette.muted);
    final state = tester.widget<PushokStatusChip>(find.byKey(const Key('home_connection_state')));
    expect(state.color, PushokPalette.mint);

    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: diagnostics, confirmedConnected: true));
    expect(find.byKey(const Key('managed_recovery_notice')), findsNothing);
    expect(find.text('Статус уточняется'), findsOneWidget);
  });
  testWidgets('Revoked WireGuard access is not mislabelled expired', (tester) async {
    final expiry = (DateTime.now().millisecondsSinceEpoch ~/ 1000 + 86400) * 1000;
    await tester.pumpWidget(_screen(_lease('revoked', expiry)));
    await tester.pump();
    expect(find.text('Отозвана'), findsOneWidget);
    expect(find.textContaining('Истёк'), findsNothing);
  });

  testWidgets('Actual WireGuard expiry is shown as expiry', (tester) async {
    final expiry = (DateTime.now().millisecondsSinceEpoch ~/ 1000 - 86400) * 1000;
    await tester.pumpWidget(_screen(_lease('expired', expiry)));
    await tester.pump();
    expect(find.textContaining('Истёк'), findsOneWidget);
    expect(find.text('Отозвана'), findsNothing);
  });

  testWidgets('The no-expiry sentinel is shown as a perpetual subscription', (tester) async {
    await tester.pumpWidget(_screen(_lease('active', 253402300799000)));
    await tester.pump();
    expect(find.text('Без срока'), findsOneWidget);
    expect(find.textContaining('2912107'), findsNothing);
  });

  testWidgets('A fresh zero handshake reports waiting without inventing server failure', (tester) async {
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: const TunnelDiagnostics(
        isKnown: true, connected: true,
        statistics: TunnelStatistics(status: TunnelStatisticsStatus.available,
          rxBytes: 0, txBytes: 1024, handshakeStatus: HandshakeStatus.never),
      ),
      diagnosticsCurrent: true,
      confirmedConnected: true,
    ));
    expect(find.text('Ожидание отклика'), findsOneWidget);
    expect(find.textContaining('успешный обмен с сервером ещё не зафиксирован'), findsOneWidget);
    expect(find.text('Нет отклика сервера'), findsNothing);
    expect(find.text('↓ 0 Б ↑ 1.0 КБ'), findsOneWidget);
  });

  for (final status in [HandshakeStatus.unknown, HandshakeStatus.observed]) {
    testWidgets('A $status handshake does not report that the server has not answered', (tester) async {
      await tester.pumpWidget(_screen(_lease('active', 4102444800000),
        diagnostics: TunnelDiagnostics(
          isKnown: true, connected: true,
          statistics: TunnelStatistics(status: TunnelStatisticsStatus.available,
            rxBytes: 1024, txBytes: 2048, handshakeStatus: status,
            latestHandshakeAgeSeconds: status == HandshakeStatus.observed ? 86400 : null),
        ),
        diagnosticsCurrent: true,
        confirmedConnected: true,
      ));
      expect(find.text('Туннель включён'), findsOneWidget);
      expect(find.text('Ожидание отклика'), findsNothing);
      expect(find.textContaining('успешный обмен с сервером ещё не зафиксирован'), findsNothing);
    });
  }

  testWidgets('A stale zero handshake cannot describe the current connection', (tester) async {
    await tester.pumpWidget(_screen(_lease('active', 4102444800000),
      diagnostics: const TunnelDiagnostics(
        isKnown: true, connected: true,
        statistics: TunnelStatistics(status: TunnelStatisticsStatus.available,
          rxBytes: 0, txBytes: 1024, handshakeStatus: HandshakeStatus.never),
      ),
      confirmedConnected: true,
    ));
    expect(find.text('Статус уточняется'), findsOneWidget);
    expect(find.text('Ожидание отклика'), findsNothing);
    expect(find.textContaining('успешный обмен с сервером ещё не зафиксирован'), findsNothing);
    expect(find.text('↓ 0 Б ↑ 1.0 КБ'), findsNothing);
  });
}
