import 'package:material_ui/material_ui.dart';

import '../design/pushok_theme.dart';
import '../models/moscow_time.dart';
import '../platform/subscriptions.dart';
import '../platform/tunnel_diagnostics.dart';
import '../platform/wireguard_profiles.dart';

/// Truthful home-only summary. No invented latency, expiry or tunnel health.
class FlowConnectionVitals extends StatelessWidget {
  const FlowConnectionVitals({
    super.key,
    required this.diagnostics,
    required this.diagnosticsCurrent,
    required this.confirmedConnected,
    required this.connecting,
    required this.nativeBusy,
    required this.ownsTunnel,
    required this.recovery,
    required this.isAndroid,
    this.latencyMs,
    this.renew,
    this.selected,
    this.subscriptions,
    this.connectionError,
    this.selectionCurrent = false,
  });

  final int? latencyMs;
  final VoidCallback? renew;
  final TunnelDiagnostics diagnostics;
  final bool diagnosticsCurrent;
  final bool confirmedConnected;
  final bool connecting;
  final bool nativeBusy;
  final bool ownsTunnel;
  final TunnelRecovery recovery;
  bool get recovering => recovery != TunnelRecovery.none;
  final bool isAndroid;
  final bool selectionCurrent;
  final WireGuardProfileSummary? selected;
  final SubscriptionStatus? subscriptions;
  final String? connectionError;

  static String formatBytes(int? value) {
    if (value == null || value < 0) return '—';
    if (value < 1024) return value.toString() + ' Б';
    if (value < 1024 * 1024) return (value / 1024).toStringAsFixed(1) + ' КБ';
    if (value < 1024 * 1024 * 1024) {
      return (value / (1024 * 1024)).toStringAsFixed(1) + ' МБ';
    }
    return (value / (1024 * 1024 * 1024)).toStringAsFixed(1) + ' ГБ';
  }

  FlowSubscription? get _selectedSubscription {
    final id = selectionCurrent ? selected?.subscriptionId : null;
    if (id == null) return null;
    for (final sub in subscriptions?.subscriptions ?? const <FlowSubscription>[]) {
      if (sub.id == id) return sub;
    }
    return null;
  }

  String get _expires {
    final sub = _selectedSubscription;
    if (sub == null || sub.expiresAt == null) return 'Не указан';
    final expiry = sub.expiresAt!;
    final formatted = formatMoscowDate(expiry);
    final now = DateTime.now();
    final remaining = expiry.difference(now).inSeconds;
    final access = sub.effectiveState(now);
    // Revocation is different from expiry: do not report a revoked lease
    // as though its purchased term merely elapsed.
    if (access == SubscriptionAccessState.revoked) return 'Отозвана';
    // Shop uses the final representable timestamp as its no-expiry sentinel.
    // Displaying it as a date produces a misleading 2.9-million-day lease.
    if (expiry.year >= 9999 && access == SubscriptionAccessState.active) {
      return 'Без срока';
    }
    if (remaining <= 0 || access == SubscriptionAccessState.expired) {
      return 'Истёк ' + formatted;
    }
    if (remaining < 86400) return 'До ' + formatted + ' · <1 дня';
    return 'До ' + formatted + ' · ' + ((remaining + 86399) ~/ 86400).toString() + ' дн.';
  }

  bool get _noHandshake => confirmedConnected && diagnosticsCurrent &&
      diagnostics.protocol == TunnelProtocol.wireguard &&
      diagnostics.statistics.status == TunnelStatisticsStatus.available &&
      diagnostics.statistics.handshakeStatus == HandshakeStatus.never;

  String? get _managedNotice => !diagnosticsCurrent ? null : switch (diagnostics.managedRecovery) {
    'waiting_network' => 'Ожидаем доступ к сети телефона.',
    'switching' => 'Переключаем подключение на резервный сервер.',
    'probe_unavailable' => 'Проверка связи временно недоступна. Повторим её автоматически.',
    'guard_required' => 'Проверка связи не прошла. Системная защита перехода не подтверждена, '
      'поэтому автопереключение недоступно. Можно отключить подключение и выбрать резерв в «Серверы и подписки».',
    'exhausted' => 'Проверка связи на доступных серверах не прошла. Туннель включён; повторите попытку позже.',
    'unavailable' => 'Не удалось переключить сервер. Проверьте соединение и повторите попытку.',
    'authorization_required' => 'Для переключения сервера нужно восстановить доступ к аккаунту.',
    'subscription_expired' => 'Срок доступа истёк. Продлите подписку и обновите подключение.',
    _ => null,
  };

  String get _state => connecting
      ? (ownsTunnel ? 'Отключение туннеля' : 'Соединение устанавливается')
      : nativeBusy ? 'Состояние изменяется'
      : recovery == TunnelRecovery.waitingNetwork ? 'Ожидание сети'
      : recovery == TunnelRecovery.reconnecting ? 'Восстанавливается'
      : isAndroid && !diagnosticsCurrent ? 'Статус уточняется'
      : diagnostics.managedRecovery == 'waiting_network' ? 'Ожидание сети'
      : diagnostics.managedRecovery == 'switching' ? 'Переключаем сервер'
      : const {'guard_required', 'exhausted', 'unavailable'}.contains(diagnostics.managedRecovery)
          ? 'Связь не подтверждена'
      : _noHandshake ? 'Ожидание отклика' : confirmedConnected ? 'Туннель включён' : 'Статус: отключено';

  Widget _metric(String title, String value, IconData icon) => Expanded(
    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Row(children: [
        Icon(icon, color: PushokPalette.glowCyan, size: 15),
        const SizedBox(width: 5),
        Flexible(child: Text(title, maxLines: 1, overflow: TextOverflow.ellipsis,
          style: const TextStyle(color: PushokPalette.muted, fontSize: 11))),
      ]),
      const SizedBox(height: 4),
      Text(value, maxLines: 2, overflow: TextOverflow.ellipsis,
          style: const TextStyle(fontWeight: FontWeight.w700, fontSize: 12)),
    ]),
  );

  @override
  Widget build(BuildContext context) {
    final sample = diagnostics.statistics;
    final fresh = confirmedConnected && diagnosticsCurrent &&
        sample.status == TunnelStatisticsStatus.available;
    final handshake = fresh && diagnostics.protocol == TunnelProtocol.wireguard &&
        sample.handshakeStatus == HandshakeStatus.observed &&
        sample.latestHandshakeAgeSeconds != null
        ? sample.latestHandshakeAgeSeconds.toString() + ' с назад'
        : '—';
    final traffic = fresh ? '↓ ' + formatBytes(sample.rxBytes) + ' ↑ ' +
        formatBytes(sample.txBytes) : '—';
    final latency = confirmedConnected && diagnosticsCurrent && ownsTunnel &&
        !connecting && !nativeBusy && !recovering && latencyMs != null &&
        latencyMs! >= 0 && latencyMs! <= 3000 ? '$latencyMs мс' : '—';
    return PushokPanel(child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(children: [Expanded(child: PushokStatusChip(stretch: true,
          key: const Key('home_connection_state'),
          label: _state,
          icon: connecting || nativeBusy || recovering ? Icons.sync :
              !diagnosticsCurrent ? Icons.info_outline :
              ownsTunnel ? Icons.shield_outlined : Icons.circle,
          color: connecting || nativeBusy || recovering ? PushokPalette.glowCyan :
              !diagnosticsCurrent ? PushokPalette.muted :
              _noHandshake || (_managedNotice != null &&
                  diagnostics.managedRecovery != 'probe_unavailable') ? PushokPalette.orange :
                  ownsTunnel ? PushokPalette.mint : PushokPalette.orange,
        )), if (renew != null) ...[
          const SizedBox(width: 10),
          Expanded(child: Semantics(button: true, child: InkWell(key: const Key('home_renew_subscription'),
            onTap: renew, child: const PushokStatusChip(stretch: true, label: 'Продлить',
              icon: Icons.event_repeat_outlined, color: PushokPalette.glowCyan)))),
        ]]),
        const SizedBox(height: 11),
        Row(children: [
          _metric('Отклик', latency, Icons.speed_outlined),
          const SizedBox(width: 10),
          _metric(_selectedSubscription?.name == 'Гостевой доступ Pushok' ? 'Гостевой доступ' : 'Срок подписки', _expires, Icons.event_available_outlined),
        ]),
        const SizedBox(height: 10),
        Row(children: [
          _metric('Трафик', traffic, Icons.swap_vert_outlined),
          const SizedBox(width: 10),
          _metric('Последний отклик', handshake, Icons.sync_alt_outlined),
        ]),
        if (_noHandshake) ...[
          const SizedBox(height: 8),
          const Text('Туннель включён, но успешный обмен с сервером ещё не зафиксирован.', style: TextStyle(color: PushokPalette.orange, fontSize: 12)),
        ],
        if (_managedNotice != null) ...[
          const SizedBox(height: 8),
          Text(_managedNotice!, key: const Key('managed_recovery_notice'),
            style: TextStyle(color: diagnostics.managedRecovery == 'probe_unavailable'
                ? PushokPalette.muted : PushokPalette.orange, fontSize: 12)),
        ],
        if (connectionError != null) ...[
          const SizedBox(height: 9),
          Text(connectionError!, key: const Key('connection_error'),
            style: const TextStyle(color: PushokPalette.orange, fontSize: 12)),
        ],
      ],
    ));
  }
}
