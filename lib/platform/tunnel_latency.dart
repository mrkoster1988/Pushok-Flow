/// One native TCP connection measurement through the owned VPN network.
/// This does not include DNS lookup time or measure ICMP RTT or throughput.
/// Only the bounded duration and address family are retained for presentation.
class TunnelLatencyMeasurement {
  const TunnelLatencyMeasurement._(this.durationMs, this.ipFamily);

  const TunnelLatencyMeasurement.unavailable()
      : durationMs = null,
        ipFamily = null;

  final int? durationMs;
  final String? ipFamily;

  bool get available => durationMs != null;

  factory TunnelLatencyMeasurement.fromPlatform(Object? raw) {
    const fields = {
      'schemaVersion', 'status', 'kind', 'target', 'durationMs', 'ipFamily',
    };
    if (raw is! Map || raw.length != fields.length ||
        !fields.every(raw.containsKey)) {
      return const TunnelLatencyMeasurement.unavailable();
    }
    final schema = raw['schemaVersion'];
    final duration = raw['durationMs'];
    final family = raw['ipFamily'];
    // An unavailable, stale or malformed payload cannot retain an earlier
    // successful duration. A real zero is accepted only in a valid ok result.
    if (schema is! int || schema != 1 || raw['status'] != 'ok' ||
        raw['kind'] != 'tcp_connect' || raw['target'] != 'pushok_shop' ||
        duration is! int || duration < 0 || duration > 3000 ||
        family is! String || !const {'ipv4', 'ipv6'}.contains(family)) {
      return const TunnelLatencyMeasurement.unavailable();
    }
    return TunnelLatencyMeasurement._(duration, family);
  }
}
