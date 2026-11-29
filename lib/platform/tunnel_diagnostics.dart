/// Aggregate tunnel observations only. No configuration or native exception
/// text is retained by these presentation models.
enum TunnelStatisticsStatus { available, inactive, unavailable }

enum HandshakeStatus { observed, never, unknown }

enum TunnelProtocol { wireguard, vless, unknown }

enum TunnelRecovery { none, waitingNetwork, reconnecting }

const _maxNativeInteger = 0x7fffffffffffffff;
// Keep seconds safe for callers that use Dart's microsecond-based Duration.
const _maxDurationSeconds = _maxNativeInteger ~/ 1000000;
const _safeErrorCodes = <String>{
  'WG_CONNECT_FAILED',
  'WG_DISCONNECT_FAILED',
  'WG_STATUS_FAILED',
  'XRAY_CONNECT_FAILED',
  'XRAY_DISCONNECT_FAILED',
  'XRAY_STATUS_FAILED',
  'XRAY_STATE_UNAVAILABLE',
  'ROUTES_APPS_UNAVAILABLE',
  'ROUTES_APPS_CHECK_FAILED',
};

int? _nonNegativeInteger(Object? value, {int maximum = _maxNativeInteger}) =>
    value is int && value >= 0 && value <= maximum ? value : null;

String? _safeErrorCode(Object? value) =>
    value is String && _safeErrorCodes.contains(value) ? value : null;

class TunnelStatistics {
  const TunnelStatistics({
    required this.status,
    this.rxBytes,
    this.txBytes,
    this.latestHandshakeAgeSeconds,
    this.handshakeStatus = HandshakeStatus.unknown,
  });

  const TunnelStatistics.unavailable()
      : status = TunnelStatisticsStatus.unavailable,
        rxBytes = null,
        txBytes = null,
        latestHandshakeAgeSeconds = null,
        handshakeStatus = HandshakeStatus.unknown;

  const TunnelStatistics.inactive()
      : status = TunnelStatisticsStatus.inactive,
        rxBytes = null,
        txBytes = null,
        latestHandshakeAgeSeconds = null,
        handshakeStatus = HandshakeStatus.unknown;

  final TunnelStatisticsStatus status;
  final int? rxBytes;
  final int? txBytes;
  final int? latestHandshakeAgeSeconds;
  final HandshakeStatus handshakeStatus;

  /// Decode an active tunnel's counters. A failed or empty native read must not
  /// become a valid zero-byte measurement or a recent handshake.
  factory TunnelStatistics.fromPlatform(Object? value, {bool wireGuardHandshake = true}) {
    if (value is! Map || value['status'] != 'available') {
      return const TunnelStatistics.unavailable();
    }
    final rx = _nonNegativeInteger(value['rxBytes']);
    final tx = _nonNegativeInteger(value['txBytes']);
    if (rx == null || tx == null) {
      return const TunnelStatistics.unavailable();
    }

    final age = _nonNegativeInteger(value['latestHandshakeAgeSeconds'],
        maximum: _maxDurationSeconds);
    var handshake = HandshakeStatus.unknown;
    int? observedAge;
    if (wireGuardHandshake && value['handshakeStatus'] == 'observed' && age != null) {
      handshake = HandshakeStatus.observed;
      observedAge = age;
    } else if (wireGuardHandshake && value['handshakeStatus'] == 'never' &&
        value['latestHandshakeAgeSeconds'] == null) {
      handshake = HandshakeStatus.never;
    }
    // Unknown, missing or contradictory handshake fields do not invalidate
    // independently valid byte counters. The age is discarded in those cases.
    return TunnelStatistics(
      status: TunnelStatisticsStatus.available,
      rxBytes: rx,
      txBytes: tx,
      latestHandshakeAgeSeconds: observedAge,
      handshakeStatus: handshake,
    );
  }
}

class TunnelDiagnostics {
  const TunnelDiagnostics({
    required this.isKnown,
    required this.connected,
    bool? ownsTunnel,
    this.protocol = TunnelProtocol.wireguard,
    this.transitioning = false,
    this.recovery = TunnelRecovery.none,
    this.uptimeSeconds = 0,
    this.lastErrorCode,
    this.managedRecovery = 'idle',
    this.statistics = const TunnelStatistics.unavailable(),
  }) : ownsTunnel = ownsTunnel ?? connected;

  const TunnelDiagnostics.unavailable({this.connected = false, bool? ownsTunnel})
      : isKnown = false,
        ownsTunnel = ownsTunnel ?? connected,
        protocol = TunnelProtocol.unknown,
        transitioning = false,
        recovery = TunnelRecovery.none,
        uptimeSeconds = 0,
        lastErrorCode = null,
        managedRecovery = 'idle',
        statistics = const TunnelStatistics.unavailable();

  /// Whether native state was read successfully; `connected` alone can be a
  /// retained last-known state used to keep a disconnect action available.
  final bool isKnown;
  final bool connected;
  /// Session/resource ownership also survives a temporary loss of the physical network.
  /// Only an explicit Stop or a confirmed release permits another connection or edits.
  final bool ownsTunnel;
  final TunnelProtocol protocol;
  final bool transitioning;
  final TunnelRecovery recovery;
  bool get recovering => recovery != TunnelRecovery.none;
  final int uptimeSeconds;
  final String? lastErrorCode;
  /// Optional native recovery observation; never inferred from the local UP bit.
  final String managedRecovery;
  final TunnelStatistics statistics;

  factory TunnelDiagnostics.fromPlatform(Object? value) {
    if (value is! Map) return const TunnelDiagnostics.unavailable();
    final active = value['connected'];
    final owned = value.containsKey('ownsTunnel') ? value['ownsTunnel'] : active;
    final state = value['state'];
    final error = _safeErrorCode(value['lastErrorCode']);
    const managedStates = {'idle', 'checking', 'ready', 'waiting_network', 'switching',
      'guard_required', 'exhausted', 'unavailable', 'probe_unavailable',
      'authorization_required', 'subscription_expired'};
    final managed = value['managedRecovery'] is String && managedStates.contains(value['managedRecovery'])
        ? value['managedRecovery'] as String : 'idle';
    // Payloads from the original bridge do not include a protocol. An explicit
    // invalid value must never be presented as a WireGuard observation.
    final protocol = !value.containsKey('protocol')
        ? TunnelProtocol.wireguard
        : switch (value['protocol']) {
            'wireguard' => TunnelProtocol.wireguard,
            'vless' => TunnelProtocol.vless,
            _ => TunnelProtocol.unknown,
          };

    TunnelDiagnostics unknown() => TunnelDiagnostics(
      isKnown: false,
      connected: active is bool && active,
      ownsTunnel: owned == true || active == true,
      protocol: protocol,
      lastErrorCode: error,
    );

    if (active is! bool || owned is! bool || state is! String ||
        protocol == TunnelProtocol.unknown || (active && !owned)) {
      return unknown();
    }
    if (state == 'waiting_network' || state == 'reconnecting') {
      // Recovery requires explicit ownership from the new bridge. It cannot be
      // inferred from an old Boolean or attached to an unrelated protocol.
      if (!value.containsKey('ownsTunnel') || active || !owned ||
          protocol != TunnelProtocol.vless) return unknown();
      return TunnelDiagnostics(
        isKnown: true,
        connected: false,
        ownsTunnel: true,
        protocol: protocol,
        recovery: state == 'waiting_network'
            ? TunnelRecovery.waitingNetwork : TunnelRecovery.reconnecting,
        lastErrorCode: error,
      );
    }
    if (state == 'transitioning') {
      return TunnelDiagnostics(
        isKnown: true,
        connected: active,
        ownsTunnel: owned,
        protocol: protocol,
        transitioning: true,
        managedRecovery: managed,
        lastErrorCode: error,
      );
    }
    if (state == 'disconnected' && !active && !owned) {
      return TunnelDiagnostics(
        isKnown: true,
        connected: false,
        ownsTunnel: false,
        protocol: protocol,
        lastErrorCode: error,
        statistics: const TunnelStatistics.inactive(),
      );
    }
    if (state != 'connected' || !active) return unknown();

    final uptime = _nonNegativeInteger(value['uptimeSeconds'],
        maximum: _maxDurationSeconds);
    if (uptime == null) return unknown();
    return TunnelDiagnostics(
      isKnown: true,
      connected: true,
      ownsTunnel: true,
      protocol: protocol,
      uptimeSeconds: uptime,
      lastErrorCode: error,
      managedRecovery: managed,
      statistics: TunnelStatistics.fromPlatform(value['statistics'],
          wireGuardHandshake: protocol == TunnelProtocol.wireguard),
    );
  }
}
