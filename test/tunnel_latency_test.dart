import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pushok_flow/platform/tunnel_latency.dart';
import 'package:pushok_flow/platform/wireguard_tunnel.dart';

Map<String, Object?> _measurement({int durationMs = 42, String ipFamily = 'ipv4'}) => {
  'schemaVersion': 1,
  'status': 'ok',
  'kind': 'tcp_connect',
  'target': 'pushok_shop',
  'durationMs': durationMs,
  'ipFamily': ipFamily,
};

void _expectUnavailable(TunnelLatencyMeasurement result) {
  expect(result.available, isFalse);
  expect(result.durationMs, isNull);
  expect(result.ipFamily, isNull);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('shop.pushok.flow/app_routes');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('Valid TCP measurements preserve a real zero and the native bounds', () {
    for (final duration in [0, 42, 3000]) {
      for (final family in ['ipv4', 'ipv6']) {
        final result = TunnelLatencyMeasurement.fromPlatform(
          _measurement(durationMs: duration, ipFamily: family));
        expect(result.available, isTrue);
        expect(result.durationMs, duration);
        expect(result.ipFamily, family);
      }
    }
    _expectUnavailable(const TunnelLatencyMeasurement.unavailable());
  });

  test('Malformed payloads and unrecognized versions or targets have no measurement', () {
    final invalid = <Object?>[
      null, false, 42, 'PRIVATE_NATIVE_DETAILS', <Object?>[], <String, Object?>{},
      for (final field in _measurement().keys) _measurement()..remove(field),
      {..._measurement(), 'privateKey': 'PRIVATE_NATIVE_DETAILS'},
      {..._measurement(), 'schemaVersion': 0},
      {..._measurement(), 'schemaVersion': 2},
      {..._measurement(), 'schemaVersion': 1.0},
      {..._measurement(), 'schemaVersion': '1'},
      {..._measurement(), 'schemaVersion': true},
      {..._measurement(), 'kind': 'icmp_ping'},
      {..._measurement(), 'kind': 'tcp_connect '},
      {..._measurement(), 'kind': null},
      {..._measurement(), 'target': 'PRIVATE_NATIVE_DETAILS'},
      {..._measurement(), 'target': 'pushok.shop'},
      {..._measurement(), 'target': null},
      for (final status in <Object?>[null, true, 1, 'OK', 'stale', 'unknown'])
        {..._measurement(), 'status': status},
      for (final duration in <Object?>[
        null, true, false, -1, 3001, 42.0, double.nan, double.infinity,
        '42', 0x7fffffffffffffff, BigInt.one,
      ]) {..._measurement(), 'durationMs': duration},
      for (final family in <Object?>[null, true, 4, '4', 'IPv4', 'ipv4 ', 'ipv7'])
        {..._measurement(), 'ipFamily': family},
    ];
    for (final raw in invalid) {
      final result = TunnelLatencyMeasurement.fromPlatform(raw);
      _expectUnavailable(result);
      expect(result.toString(), isNot(contains('PRIVATE_NATIVE_DETAILS')));
    }
  });

  test('Unavailable results discard stale success fields without inventing zero', () {
    for (final payload in [
      {..._measurement(), 'status': 'unavailable', 'durationMs': null, 'ipFamily': null},
      {..._measurement(), 'status': 'unavailable'},
      {..._measurement(durationMs: 0), 'status': 'unavailable'},
      {..._measurement(), 'status': 'unavailable', 'durationMs': null},
      {..._measurement(), 'status': 'unavailable', 'ipFamily': null},
    ]) {
      _expectUnavailable(TunnelLatencyMeasurement.fromPlatform(payload));
    }
  });

  test('Decoded measurements retain no mutable platform payload', () {
    final raw = _measurement(ipFamily: 'ipv6');
    final result = TunnelLatencyMeasurement.fromPlatform(raw);
    raw['durationMs'] = 0;
    raw['ipFamily'] = 'PRIVATE_NATIVE_DETAILS';
    raw['privateKey'] = 'PRIVATE_NATIVE_DETAILS';
    expect(result.available, isTrue);
    expect(result.durationMs, 42);
    expect(result.ipFamily, 'ipv6');
    expect(result.toString(), isNot(contains('PRIVATE_NATIVE_DETAILS')));
  });

  test('Bridge invokes only the fixed native method without target arguments', () async {
    final calls = <MethodCall>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return _measurement(durationMs: 73, ipFamily: 'ipv6');
    });
    final result = await WireGuardTunnel.measureTunnelLatency(isAndroid: true);
    expect(result.available, isTrue);
    expect(result.durationMs, 73);
    expect(result.ipFamily, 'ipv6');
    expect(calls.single.method, 'measureTunnelLatency');
    expect(calls.single.arguments, isNull);
  });

  test('Unsupported platforms never invoke native or physical-network probes', () async {
    var calls = 0;
    messenger.setMockMethodCallHandler(channel, (_) async {
      calls++;
      return _measurement();
    });
    _expectUnavailable(await WireGuardTunnel.measureTunnelLatency(isAndroid: false));
    expect(calls, 0);
  });

  test('Malformed data and native failures never return a previous measurement', () async {
    messenger.setMockMethodCallHandler(channel, (_) async => _measurement());
    expect((await WireGuardTunnel.measureTunnelLatency(isAndroid: true)).available, isTrue);
    for (final raw in <Object?>[
      null, 42, 'PRIVATE_NATIVE_DETAILS',
      {..._measurement(), 'durationMs': 42.0},
      {..._measurement(), 'status': 'unavailable'},
      {..._measurement(), 'privateDetails': 'PRIVATE_NATIVE_DETAILS'},
    ]) {
      messenger.setMockMethodCallHandler(channel, (_) async => raw);
      _expectUnavailable(await WireGuardTunnel.measureTunnelLatency(isAndroid: true));
    }
    for (final error in [
      MissingPluginException('PRIVATE_NATIVE_DETAILS'),
      PlatformException(code: 'PRIVATE_NATIVE_DETAILS',
        message: 'PRIVATE_NATIVE_DETAILS', details: {'key': 'PRIVATE_NATIVE_DETAILS'}),
      const FormatException('PRIVATE_NATIVE_DETAILS'),
    ]) {
      messenger.setMockMethodCallHandler(channel, (_) async => throw error);
      final result = await WireGuardTunnel.measureTunnelLatency(isAndroid: true);
      _expectUnavailable(result);
      expect(result.toString(), isNot(contains('PRIVATE_NATIVE_DETAILS')));
    }
  });

  testWidgets('A stalled channel times out and ignores its late success', (tester) async {
    final gate = Completer<Object?>();
    var calls = 0;
    messenger.setMockMethodCallHandler(channel, (_) {
      calls++;
      return gate.future;
    });
    TunnelLatencyMeasurement? completed;
    final pending = WireGuardTunnel.measureTunnelLatency(isAndroid: true)
        .then((result) => completed = result);
    await tester.pump();
    expect(calls, 1);
    await tester.pump(const Duration(milliseconds: 3999));
    expect(completed, isNull);
    await tester.pump(const Duration(milliseconds: 1));
    await pending;
    _expectUnavailable(completed!);

    gate.complete(_measurement());
    await tester.pump();
    _expectUnavailable(completed!);
    expect(calls, 1);
  });
}
