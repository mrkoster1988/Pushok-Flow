import 'dart:async';

import 'package:flutter/services.dart';

import 'wireguard_profiles.dart';

enum SubscriptionFormat { vless, wireGuardV1, wireGuardV2, wireGuardV3 }

enum SubscriptionAccessState { active, expired, revoked }

/// Public subscription metadata. The personal URL is deliberately absent.
class FlowSubscription {
  const FlowSubscription({
    required this.id,
    required this.name,
    required this.host,
    required this.profileCount,
    required this.updatedAt,
    this.skippedProfileCount = 0,
    this.expiresAt,
    this.usedBytes,
    this.totalBytes,
    this.format = SubscriptionFormat.vless,
    this.state = SubscriptionAccessState.active,
  });

  final String id;
  final String name;
  final String host;
  final int profileCount;
  /// Unsupported entries omitted from the last successfully saved server list.
  final int skippedProfileCount;
  final DateTime updatedAt;
  final DateTime? expiresAt;
  final int? usedBytes;
  final int? totalBytes;
  final SubscriptionFormat format;
  /// The provider's declared state. A stored active lease may expire locally.
  final SubscriptionAccessState state;

  bool get isWireGuard => format == SubscriptionFormat.wireGuardV1 ||
      format == SubscriptionFormat.wireGuardV2 || format == SubscriptionFormat.wireGuardV3;

  SubscriptionAccessState effectiveState(DateTime now) {
    // Legacy VLESS expiry is informational and never authorizes a new policy.
    if (!isWireGuard) return SubscriptionAccessState.active;
    if (state != SubscriptionAccessState.active) return state;
    return expiresAt != null && !expiresAt!.isAfter(now)
        ? SubscriptionAccessState.expired : SubscriptionAccessState.active;
  }
}

class SubscriptionStatus {
  const SubscriptionStatus.empty()
      : subscriptions = const [], automaticUpdatesEnabled = true,
        shopAutoSyncEnabled = false, shopSyncState = 'idle',
        busy = false, errorCode = null, refreshErrors = const {};

  SubscriptionStatus._(List<FlowSubscription> values,
      this.automaticUpdatesEnabled, this.busy, this.errorCode,
      Map<String, String> refreshErrors, this.shopAutoSyncEnabled, this.shopSyncState)
      : subscriptions = List.unmodifiable(values),
        refreshErrors = Map.unmodifiable(refreshErrors);

  static const maxSubscriptions = 5;
  static const _refreshErrorCodes = {
    'SUBSCRIPTION_URL_INVALID', 'SUBSCRIPTION_INVALID', 'SUBSCRIPTION_TOO_LARGE',
    'SUBSCRIPTION_EMPTY', 'SUBSCRIPTION_UNSUPPORTED',
    'SUBSCRIPTION_NETWORK_ERROR', 'SUBSCRIPTION_TLS_ERROR', 'SUBSCRIPTION_AUTH_REQUIRED',
  };
  static final _id = RegExp(
      r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$');
  final List<FlowSubscription> subscriptions;
  final bool automaticUpdatesEnabled;
  /// Defaults remain disabled until the user explicitly consents.
  final bool shopAutoSyncEnabled;
  /// Native-only exchange statuses; no bearer URL, ticket or user ID.
  final String shopSyncState;
  final bool busy;
  final String? errorCode;
  /// Last provider failures for current subscriptions; never contains URLs or messages.
  final Map<String, String> refreshErrors;

  factory SubscriptionStatus.fromPlatform(Object? raw) {
    const invalid = FormatException('Invalid subscription status');
    if (raw is! Map || raw.keys.any((key) => !const {
          'subscriptions', 'automaticUpdatesEnabled', 'busy', 'errorCode',
          'refreshErrors', 'shopAutoSyncEnabled', 'shopSyncState',
        }.contains(key)) ||
        raw['subscriptions'] is! List ||
        raw['automaticUpdatesEnabled'] is! bool) throw invalid;
    final busy = raw['busy'] ?? false;
    final errorCode = raw['errorCode'];
    final shopEnabled = raw.containsKey('shopAutoSyncEnabled')
        ? raw['shopAutoSyncEnabled'] : false;
    final shopState = raw.containsKey('shopSyncState')
        ? raw['shopSyncState'] : 'idle';
    const shopStates = {
      'idle', 'active', 'pending', 'expired', 'revoked', 'disabled',
      'unavailable', 'link_disabled',
    };
    if (shopEnabled is! bool || shopState is! String ||
        !shopStates.contains(shopState)) throw invalid;
    if (busy is! bool || (errorCode != null &&
        (errorCode is! String || !RegExp(r'^[A-Z_]{1,64}$').hasMatch(errorCode)))) throw invalid;
    final entries = raw['subscriptions'] as List;
    if (entries.length > maxSubscriptions) throw invalid;
    final seen = <String>{};
    final subscriptions = <FlowSubscription>[];
    DateTime? date(Object? value, {bool mandatory = false}) {
      if (value == null && !mandatory) return null;
      if (value is! int || value < 0 || value > 8640000000000000) throw invalid;
      return DateTime.fromMillisecondsSinceEpoch(value);
    }
    int? bytes(Object? value) {
      if (value == null) return null;
      if (value is! int || value < 0) throw invalid;
      return value;
    }
    const keys = {'id', 'name', 'host', 'profileCount', 'skippedProfileCount', 'updatedAt',
      'expiresAt', 'usedBytes', 'totalBytes', 'format', 'state'};
    for (final entry in entries) {
      if (entry is! Map || entry.keys.any((key) => !keys.contains(key))) throw invalid;
      final id = entry['id'];
      final name = entry['name'];
      final host = entry['host'];
      final count = entry['profileCount'];
      final skippedCount = entry.containsKey('skippedProfileCount')
          ? entry['skippedProfileCount'] : 0;
      final format = switch (entry.containsKey('format') ? entry['format'] : 'vless') {
        'vless' => SubscriptionFormat.vless,
        'wireguard-v1' => SubscriptionFormat.wireGuardV1,
        'wireguard-v2' => SubscriptionFormat.wireGuardV2,
        'wireguard-v3' => SubscriptionFormat.wireGuardV3,
        _ => throw invalid,
      };
      final state = switch (entry.containsKey('state') ? entry['state'] : 'active') {
        'active' => SubscriptionAccessState.active,
        'expired' => SubscriptionAccessState.expired,
        'revoked' => SubscriptionAccessState.revoked,
        _ => throw invalid,
      };
      if (id is! String || !_id.hasMatch(id) || !seen.add(id) ||
          name is! String || !WireGuardProfiles.isValidName(name) ||
          host is! String || host.isEmpty || host.length > 253 ||
          RegExp(r'[\s/@?#\u0000-\u001f\u007f]').hasMatch(host) ||
          count is! int || count < 0 || count > WireGuardProfiles.maxProfiles ||
          skippedCount is! int || skippedCount < 0 || skippedCount > 200) {
        throw invalid;
      }
      if (format == SubscriptionFormat.wireGuardV1 || format == SubscriptionFormat.wireGuardV2 ||
          format == SubscriptionFormat.wireGuardV3) {
        final expiry = entry['expiresAt'];
        if (!entry.containsKey('state') || expiry is! int || expiry <= 0 ||
            expiry > 253402300799000 || expiry % 1000 != 0 ||
            skippedCount != 0 || entry['usedBytes'] != null || entry['totalBytes'] != null ||
            (state == SubscriptionAccessState.active ? count == 0 : count != 0)) {
          throw invalid;
        }
      } else if (state != SubscriptionAccessState.active) {
        throw invalid;
      }
      subscriptions.add(FlowSubscription(id: id, name: name, host: host,
        profileCount: count, skippedProfileCount: skippedCount,
        format: format, state: state,
        updatedAt: date(entry['updatedAt'], mandatory: true)!,
        expiresAt: date(entry['expiresAt']), usedBytes: bytes(entry['usedBytes']),
        totalBytes: bytes(entry['totalBytes'])));
    }
    final errors = <String, String>{};
    if (raw.containsKey('refreshErrors')) {
      final failures = raw['refreshErrors'];
      if (failures is! Map || failures.length > maxSubscriptions) throw invalid;
      for (final entry in failures.entries) {
        final id = entry.key;
        final code = entry.value;
        if (id is! String || !seen.contains(id) || code is! String ||
            !_refreshErrorCodes.contains(code)) throw invalid;
        errors[id] = code;
      }
    }
    return SubscriptionStatus._(subscriptions, raw['automaticUpdatesEnabled'] as bool,
      busy, errorCode as String?, errors, shopEnabled, shopState);
  }
}

/// Only native ticket redemption may produce a verified Shop handoff.
sealed class PendingSubscriptionLink {
  const PendingSubscriptionLink();

  static PendingSubscriptionLink? decode(Object? raw) {
    if (raw is Map && raw['source'] == 'shopTicket') {
      return VerifiedShopConnection.fromPlatform(raw);
    }
    return SubscriptionDraft.fromPlatform(raw);
  }
}

/// Identifies a feed resolved by the native Shop ticket exchange.
final class VerifiedShopConnection extends PendingSubscriptionLink {
  const VerifiedShopConnection._(this.subscriptionId);
  final String subscriptionId;

  factory VerifiedShopConnection.fromPlatform(Map<dynamic, dynamic> raw) {
    final id = raw['subscriptionId'];
    if (raw.length != 2 || raw['source'] != 'shopTicket' ||
        id is! String || !SubscriptionStatus._id.hasMatch(id)) {
      throw const FormatException('Invalid Shop handoff');
    }
    return VerifiedShopConnection._(id);
  }
}

/// Only a protected confirmation form may display or edit this transient draft.
class SubscriptionDraft extends PendingSubscriptionLink {
  const SubscriptionDraft({required this.url, this.name = 'Моя подписка'});
  final String url;
  final String name;

  static bool validUrl(String raw) {
    if (raw.length > 4096 || raw != raw.trim() ||
        RegExp(r'[\s\u0000-\u001f\u007f]').hasMatch(raw)) return false;
    final uri = Uri.tryParse(raw);
    return uri != null && uri.scheme.toLowerCase() == 'https' &&
        uri.host.isNotEmpty && uri.userInfo.isEmpty && !uri.hasFragment;
  }

  static SubscriptionDraft? fromPlatform(Object? raw) {
    if (raw == null) return null;
    const invalid = FormatException('Invalid subscription link');
    if (raw is! Map || raw.keys.any((key) => key != 'url' && key != 'name')) {
      throw invalid;
    }
    final url = raw['url'];
    final name = raw['name'];
    if (url is! String || !validUrl(url) ||
        (name != null && (name is! String || !WireGuardProfiles.isValidName(name)))) {
      throw invalid;
    }
    return SubscriptionDraft(url: url, name: name as String? ?? 'Моя подписка');
  }
}

class FlowSubscriptions {
  FlowSubscriptions({required this.isAndroid});
  static const botUsername = '@mtproxy_pushok_bot';
  static const hubUsername = '@pushok_app';
  static const _channel = MethodChannel('shop.pushok.flow/subscriptions');
  final bool isAndroid;
  final _statusReads = <Completer<SubscriptionStatus>, Timer>{};

  void listenForPendingLinks(void Function() listener) {
    if (!isAndroid) return;
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'pendingLinkAvailable') listener();
    });
  }

  void dispose() {
    cancelStatusReads();
    if (isAndroid) _channel.setMethodCallHandler(null);
  }

  /// A screen may cancel its own read wait without touching native mutations
  /// or another bridge's pending-link listener on the shared method channel.
  void cancelStatusReads() {
    final pending = Map.of(_statusReads);
    _statusReads.clear();
    for (final entry in pending.entries) {
      entry.value.cancel();
      entry.key.completeError(PlatformException(code: 'SUBSCRIPTION_INTERRUPTED'));
    }
  }

  Future<SubscriptionStatus> _status(String method, [Object? arguments]) async {
    if (!isAndroid) throw MissingPluginException();
    return SubscriptionStatus.fromPlatform(
      await _channel.invokeMethod<Object?>(method, arguments));
  }

  // Only a read-only snapshot has a Dart deadline. Native imports, refreshes
  // and deletions own their completion and must not be reported as cancelled
  // while they may still commit their result.
  Future<SubscriptionStatus> status() {
    final result = Completer<SubscriptionStatus>();
    _statusReads[result] = Timer(const Duration(seconds: 5), () {
      _statusReads.remove(result);
      result.completeError(PlatformException(code: 'SUBSCRIPTION_STATE_UNAVAILABLE'));
    });
    unawaited(_status('status').then<void>((value) {
      _statusReads.remove(result)?.cancel();
      if (!result.isCompleted) result.complete(value);
    }, onError: (Object error, StackTrace stack) {
      _statusReads.remove(result)?.cancel();
      if (!result.isCompleted) result.completeError(error, stack);
    }));
    return result.future;
  }
  Future<String> telegramProxyState() async =>
      await _channel.invokeMethod<String>('telegramProxyState') ?? 'ready';

  Future<void> openTelegramProxy() async {
    await _channel.invokeMethod<bool>('openTelegramProxy');
  }

  Future<void> confirmTelegramProxy(bool confirmed) async {
    await _channel.invokeMethod<bool>('setTelegramProxyConfirmed', confirmed);
  }

  Future<bool> hasTelegram() async {
    try { return await _channel.invokeMethod<bool>('hasTelegram') ?? true; }
    on MissingPluginException { return true; }
  }

  Future<SubscriptionStatus> syncGuest() => _status('syncGuest');
  Future<SubscriptionStatus> syncShop() => _status('syncShop');
  Future<SubscriptionStatus> unlinkShop() => _status('unlinkShop');
  Future<SubscriptionStatus> setShopAutoSync(bool enabled) =>
      _status('setShopAutoSync', {'enabled': enabled});
  Future<SubscriptionStatus> refreshDue() => _status('refreshDue');
  Future<SubscriptionStatus> importSubscription(String url, String name) =>
      _status('importSubscription', {'url': url, 'name': name});
  Future<SubscriptionStatus> refreshSubscription(String id) =>
      _status('refreshSubscription', {'id': id});
  Future<SubscriptionStatus> deleteSubscription(String id) =>
      _status('deleteSubscription', {'id': id});
  Future<SubscriptionStatus> setAutomaticUpdates(bool enabled) =>
      _status('setAutomaticUpdates', {'enabled': enabled});
  Future<PendingSubscriptionLink?> takePendingLink() async {
    if (!isAndroid) return null;
    return PendingSubscriptionLink.decode(
      await _channel.invokeMethod<Object?>('takePendingLink'));
  }
  Future<void> openPushokAccount() async {
    if (!isAndroid) throw MissingPluginException();
    await _channel.invokeMethod<void>('openPushokAccount');
  }

  Future<void> openPushokHub() async {
    if (!isAndroid) throw MissingPluginException();
    await _channel.invokeMethod<void>('openPushokHub');
  }

  Future<void> openSupport() async {
    await _channel.invokeMethod<void>('openSupport');
  }

  Future<void> openPushokShop() async {
    if (!isAndroid) throw MissingPluginException();
    await _channel.invokeMethod<void>('openPushokShop');
  }
}

String subscriptionErrorMessage(Object error) {
  final code = error is PlatformException ? error.code : null;
  return switch (code) {
    'SHOP_LOGIN_REQUIRED' => 'Войдите в свой аккаунт Pushok, чтобы получить личное подключение.',
    'SHOP_ACCOUNT_CHANGED' => 'Это подключение связано с другим аккаунтом. Сначала отвяжите его после отключения туннеля.',
    'SHOP_LINK_CHANGED' => 'Адрес личной подписки изменился. Отвяжите старую запись и повторите добавление.',
    'SHOP_DEVICE_BOUND' => 'Установленная версия Shop всё ещё ограничивает доступ по телефону. Обновите Shop: доступ Flow должен принадлежать аккаунту Pushok.',
    'SHOP_PROOF_REPLAY' => 'Подтверждение входа уже использовано. Нажмите «Получить конфиг» ещё раз — Flow запросит новое подтверждение.',
    'SHOP_IDENTITY_CONFLICT' => 'Shop обнаружил конфликт привязки аккаунтов. Проверьте Telegram ID в карточке пользователя Shop; не создавайте второй аккаунт.',
    'SHOP_CONFLICT' => 'Shop сообщил о конфликте выдачи. Проверьте привязку пользователя и состояние подписки в админке Shop.',
    'SHOP_SERVICE_UNAVAILABLE' => 'Связь Shop и Pushok пока не настроена на сервере.',
    'SHOP_RATE_LIMITED' => 'Слишком частые запросы. Повторите попытку позже.',
    'SHOP_NETWORK_ERROR' => 'Не удалось получить подключение из Shop. Проверьте интернет.',
    'SHOP_PROTOCOL_INVALID' => 'Shop вернул неподдерживаемые данные подключения.',
    'SHOP_STORAGE_ERROR' => 'Не удалось сохранить привязку личного подключения. Повторите попытку.',
    'SUBSCRIPTION_URL_INVALID' =>
      'Нужна полная HTTPS-ссылка подписки, полученная в магазине или панели.',
    'SUBSCRIPTION_EMPTY' =>
      'В подписке нет подключений. Уточните срок доступа в магазине.',
    'SUBSCRIPTION_UNSUPPORTED' =>
      'В подписке нет поддерживаемых подключений. Нужна подписка в формате Flow.',
    'UNSUPPORTED_TRANSPORT' ||
    'UNSUPPORTED_SECURITY' || 'UNSUPPORTED_PROFILE_OPTION' =>
      'Подписка содержит неподдерживаемые подключения. Нужны ссылки VLESS: TCP с TLS или REALITY, WebSocket или gRPC с TLS.',
    'SUBSCRIPTION_INVALID' || 'INVALID_VLESS_CONFIG' =>
      'Не удалось прочитать список серверов. Проверьте ссылку подписки.',
    'SUBSCRIPTION_TOO_LARGE' => 'Список серверов слишком большой.',
    'SUBSCRIPTION_EXISTS' => 'Эта подписка уже добавлена. Обновите её серверы.',
    'SUBSCRIPTION_NOT_FOUND' || 'SUBSCRIPTION_CHANGED' =>
      'Подписка изменилась. Обновите список и повторите действие.',
    'SUBSCRIPTION_LIMIT_REACHED' => 'Можно добавить до пяти подписок.',
    'PROFILE_LIMIT_REACHED' =>
      'Для серверов подписки не хватает места: можно хранить до 20 профилей.',
    'PROFILE_NAME_INVALID' => 'Укажите название: от 1 до 64 символов.',
    'PROFILE_STORE_UNAVAILABLE' =>
      'Не удалось записать настройки. Перезапустите приложение перед повторной попыткой.',
    'VPN_ACTIVE' => 'Для обновления серверов отключите подключение Flow.',
    'VPN_BUSY' || 'SUBSCRIPTION_BUSY' =>
      'Операция уже выполняется. Дождитесь завершения и повторите действие.',
    'VPN_STATE_UNAVAILABLE' =>
      'Состояние подключения неизвестно. Обновите диагностику и повторите действие.',
    'SUBSCRIPTION_NETWORK_ERROR' || 'SUBSCRIPTION_TIMEOUT' || 'SUBSCRIPTION_DOWNLOAD_FAILED' =>
      'Не удалось загрузить подписку. Сохранённые серверы остаются на устройстве.',
    'SUBSCRIPTION_TLS_ERROR' =>
      'Не удалось проверить защищённое соединение с сервером подписки. Уточните у поставщика HTTPS-адрес и сертификат.',
    'SUBSCRIPTION_EXPIRED' =>
      'Срок доступа истёк. Обновите подписку после продления доступа.',
    'SUBSCRIPTION_REVOKED' =>
      'Доступ отозван сервисом. Проверьте подписку в панели провайдера.',
    'SUBSCRIPTION_HTTP_ERROR' || 'SUBSCRIPTION_ACCESS_DENIED' ||
    'SUBSCRIPTION_AUTH_REQUIRED' =>
      'Сервис не предоставил список серверов. Проверьте подписку в магазине.',
    'SUBSCRIPTION_REDIRECT_BLOCKED' =>
      'Сервис перенаправил ссылку на неподдерживаемый адрес. Получите актуальную HTTPS-ссылку.',
    'SUBSCRIPTION_CANCELLED' || 'SUBSCRIPTION_INTERRUPTED' =>
      'Обновление подписки прервано. Повторите его, когда Flow открыт.',
    'SUBSCRIPTION_STATE_UNAVAILABLE' || 'SUBSCRIPTION_STORE_FAILED' =>
      'Не удалось прочитать или сохранить подписку. Перезапустите приложение и повторите действие.',
    _ => 'Не удалось выполнить действие с подпиской. Сохранённые серверы остаются на устройстве.',
  };
}
