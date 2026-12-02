import 'dart:async';
import 'package:flutter/services.dart';

import 'package:material_ui/material_ui.dart';

import '../design/pushok_theme.dart';
import '../platform/account.dart';
import '../platform/subscriptions.dart';

enum _LocalAccountClear { cancelLogin, logout, recoverAccount }

class PushokAccountCard extends StatefulWidget {
  const PushokAccountCard({super.key, required this.isAndroid, this.account,
    this.subscriptions, this.onShopSynced, this.onReadyToConnect,
    this.onAccountChanged, this.onImportSubscription, this.compactHome = false,
    this.onOpenCabinet, this.onOpenHub, this.now});
  final bool isAndroid;
  /// A short login -> config flow under the main power button.
  /// The full account and balance remain in Settings -> Profile.
  final bool compactHome;
  final FlowAccount? account;
  final FlowSubscriptions? subscriptions;
  final VoidCallback? onShopSynced;
  /// Only fires after a confirmed, active Shop feed following the power tap.
  final VoidCallback? onReadyToConnect;
  final ValueChanged<bool>? onAccountChanged;
  final VoidCallback? onImportSubscription;
  final VoidCallback? onOpenCabinet;
  final VoidCallback? onOpenHub;
  final DateTime Function()? now;

  @override
  State<PushokAccountCard> createState() => PushokAccountCardState();
}

class PushokAccountCardState extends State<PushokAccountCard> with WidgetsBindingObserver {
  late final FlowAccount _account;
  late final FlowSubscriptions _shop;
  bool _shopAutoSync = false;
  bool _shopBusy = false;
  String _shopSyncState = 'idle';
  String? _shopError;
  // A recoverable, native-only owner/link mismatch. Never infer this from text.
  String? _shopBindingErrorCode;
  int _shopEpoch = 0;
  String? _shopAccountId;
  Timer? _shopAutomaticCooldown;
  Timer? _shopRateLimitCooldown;
  int _connectionIntentGeneration = 0;
  bool _connectRequested = false;
  bool _allowGuest = false;
  bool _guest = false;
  final _loginAccount = TextEditingController();
  final _loginCode = TextEditingController();
  String? _sentChallenge;
  String? _codeNotice;
  bool _manualLogin = false;
  FlowAccountStatus? _status;
  String? _error;
  bool _busy = false;
  bool _foreground = true;
  bool _recoveryDialogOpen = false;
  _LocalAccountClear? _clearingAccount;
  String? _cancellingUserCode;
  int _epoch = 0;
  Timer? _poll;
  Timer? _viewTimer;
  Timer? _shopPendingPoll;
  int? _expiryChecked;

  int get _nowMs => (widget.now?.call() ?? DateTime.now()).millisecondsSinceEpoch;
  int? get _expiresAt => _status?.pending?.expiresAt ?? _status?.sessionExpiresAt;
  bool get _expired => _expiresAt != null && _expiresAt! <= _nowMs;

  @override
  void initState() {
    super.initState();
    _account = widget.account ?? FlowAccount(isAndroid: widget.isAndroid);
    _shop = widget.subscriptions ?? FlowSubscriptions(isAndroid: widget.isAndroid);
    WidgetsBinding.instance.addObserver(this);
    final state = WidgetsBinding.instance.lifecycleState;
    _foreground = state == null || state == AppLifecycleState.resumed;
    if (widget.isAndroid) unawaited(_read());
  }

  @override
  void dispose() {
    _epoch++;
    _shopEpoch++;
    _connectionIntentGeneration++;
    _poll?.cancel();
    _viewTimer?.cancel();
    _shopPendingPoll?.cancel();
    _shopAutomaticCooldown?.cancel();
    _shopRateLimitCooldown?.cancel();
    if (widget.subscriptions == null) _shop.cancelStatusReads();
    _connectRequested = false;
    _loginAccount.dispose();
    _loginCode.dispose();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _epoch++;
    _shopEpoch++;
    _shopBusy = false;
    _poll?.cancel();
    _viewTimer?.cancel();
    _shopPendingPoll?.cancel();
    _foreground = state == AppLifecycleState.resumed;
    // A response from before switching to Telegram must not overwrite the
    // fresh, durable native snapshot read on return.
    _busy = false;
    if (_foreground && widget.isAndroid) unawaited(_read());
  }

  bool get hasActiveAccount => _status?.state == FlowAccountState.connected &&
      _status?.profile != null && !_expired && _clearingAccount == null;

  /// Parent continuations use this public counter, never account secrets, to
  /// reject a ready callback after a newer power request or local logout.
  int get connectionIntentGeneration => _connectionIntentGeneration;

  /// Called by the large power button when the selected profile belongs to
  /// Shop or no profile is installed. The login request is user-initiated;
  /// returning from Telegram continues the same short-lived connection intent.
  void requestConnection({bool allowGuest = false}) {
    if (!mounted || !_foreground || !widget.isAndroid || _clearingAccount != null) return;
    _connectionIntentGeneration++;
    _allowGuest = allowGuest;
    _connectRequested = true;
    if (_status == null) {
      unawaited(_read().then((_) => _continueConnectionRequest()));
    } else {
      _continueConnectionRequest();
    }
  }

  void _continueConnectionRequest() {
    if (!mounted || !_foreground || _busy || _clearingAccount != null) return;
    if (hasActiveAccount) {
      _guest = false;
      if (!_shopBusy) unawaited(_syncShop());
      return;
    }
    if (_status?.recoveryAvailable ?? false) {
      unawaited(_confirmRecovery());
      return;
    }
    setState(() { _guest = false; _shopError = null; _error = null; });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && _foreground && _connectRequested && !hasActiveAccount) {
        Scrollable.ensureVisible(context, duration: const Duration(milliseconds: 220));
      }
    });
  }

  Future<void> _beginLogin() async {
    _loginAccount.clear();
    _loginCode.clear();
    setState(() { _sentChallenge = null; _codeNotice = null; _manualLogin = false; });
    if (!await _run(_account.beginLogin) || !mounted) return;
    final userCode = _status?.pending?.userCode;
    if (userCode != null) await _openConfirmation(userCode);
  }

  Future<void> _openConfirmation(String userCode) async {
    if (!widget.isAndroid || !_foreground) return;
    try {
      await _account.openConfirmation(userCode);
      if (mounted && _foreground) setState(() => _codeNotice = null);
    } on PlatformException catch (error) {
      if (mounted && _foreground) {
        setState(() => _codeNotice = flowAccountErrorMessage(error));
      }
    } on MissingPluginException {
      if (mounted && _foreground) {
        setState(() => _codeNotice = 'Обновите Flow, чтобы открыть подтверждение в Telegram.');
      }
    }
  }

  Future<void> _submitCode(bool sending) async {
    final challenge = _status?.pending?.userCode;
    if (challenge == null || _busy) return;
    final value = sending ? _loginAccount.text.trim() : _loginCode.text.trim();
    final pattern = sending ? RegExp(r'^(@[A-Za-z][A-Za-z0-9_]{3,31}|[1-9][0-9]{0,15})$')
        : RegExp(r'^[0-9]{8}$');
    if (!pattern.hasMatch(value)) {
      setState(() => _codeNotice = sending ? 'Введите @имя или числовой Telegram ID.' : 'Введите 8 цифр из уведомления Pushok.');
      return;
    }
    FocusScope.of(context).unfocus();
    setState(() => _codeNotice = null);
    final done = await _run(() => sending ? _account.sendLoginCode(value) : _account.confirmLoginCode(value));
    if (!mounted || !done) return;
    final status = _status;
    if (status?.pending?.userCode != challenge) return;
    setState(() {
      if (status?.errorCode != null) {
        _codeNotice = flowAccountErrorMessage(status!.errorCode!);
      } else if (sending) {
        _sentChallenge = challenge;
        _loginAccount.clear();
      } else {
        _loginCode.clear();
      }
    });
  }

  Widget _loginOptions(bool enabled) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
    if (widget.onImportSubscription != null) OutlinedButton.icon(
      key: const Key('flow_login_link'), onPressed: enabled ? widget.onImportSubscription : null,
      icon: const Icon(Icons.qr_code), label: const Text('Личная ссылка или QR-код')),
    FilledButton.icon(key: const Key('begin_flow_login'), onPressed: enabled ? () {
      unawaited(_beginLogin());
    } : null, icon: const Icon(Icons.pin_outlined), label: const Text('Войти по коду Pushok')),
  ]);

  Widget _loginForm(FlowAccountPending pending, bool enabled, bool canClear) {
    final sent = _sentChallenge == pending.userCode;
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      const Text('Откроется Telegram или кабинет MTProxy. Проверьте аккаунт и подтвердите вход там.',
        key: Key('flow_account_waiting')),
      FilledButton.icon(
        key: const Key('open_flow_confirmation'),
        onPressed: enabled ? () => unawaited(_openConfirmation(pending.userCode)) : null,
        icon: const Icon(Icons.open_in_new),
        label: const Text('Открыть подтверждение'),
      ),
      TextButton(
        key: const Key('manual_flow_login'),
        onPressed: enabled ? () => setState(() {
          _manualLogin = !_manualLogin;
          _codeNotice = null;
        }) : null,
        child: Text(_manualLogin ? 'Вернуться к подтверждению в Telegram' : 'Ввести код вручную'),
      ),
      if (_manualLogin) ...[
        Text(sent ? 'Введите 8 цифр из уведомления бота Pushok. Код действует до 5 минут.'
            : 'Укажите Telegram ID или @имя, чтобы получить код в уведомлении Pushok.'),
        if (!sent) ...[
          TextField(key: const Key('flow_login_account'), controller: _loginAccount,
            enabled: enabled, autocorrect: false, enableSuggestions: false,
            decoration: const InputDecoration(labelText: 'Telegram ID или @имя')),
          FilledButton(onPressed: enabled ? () => unawaited(_submitCode(true)) : null,
            child: const Text('Получить код')),
          TextButton(onPressed: enabled ? () => setState(() {
            _sentChallenge = pending.userCode; _codeNotice = null;
          }) : null, child: const Text('Уже есть код для этого запроса')),
        ] else ...[
          TextField(key: const Key('flow_login_otp'), controller: _loginCode, enabled: enabled,
            keyboardType: TextInputType.number, obscureText: true, autocorrect: false, enableSuggestions: false,
            maxLength: 8, decoration: const InputDecoration(labelText: 'Код Pushok')),
          FilledButton(onPressed: enabled ? () => unawaited(_submitCode(false)) : null,
            child: const Text('Подтвердить вход')),
        ],
      ],
      if (_codeNotice != null) Text(_codeNotice!),
      TextButton(key: Key(widget.compactHome ? 'home_cancel_login' : 'cancel_flow_login'),
        onPressed: canClear ? () => unawaited(_clearAccount(_LocalAccountClear.cancelLogin, userCode: pending.userCode)) : null,
        child: const Text('Отменить вход')),
    ], key: Key(widget.compactHome ? 'home_account_code' : 'flow_account_code'));
  }

  void openRenewal() => unawaited(_openShop());

  void _schedulePoll() {
    _poll?.cancel();
    final pending = _status?.pending;
    if (!mounted || !_foreground || _busy || _clearingAccount != null ||
        pending == null || _expired || !widget.isAndroid) return;
    final now = _nowMs;
    final delay = (pending.nextPollAt - now).clamp(1000, 60000).toInt();
    _poll = Timer(Duration(milliseconds: delay), () => unawaited(_run(_account.pollLogin)));
  }

  void _scheduleViewUpdate() {
    _viewTimer?.cancel();
    if (!mounted || !_foreground || _clearingAccount != null || !widget.isAndroid) return;
    final expires = _expiresAt;
    if (expires == null) { _expiryChecked = null; return; }
    final now = _nowMs;
    if (expires <= now) {
      // Read the native authority once at this deadline. A failed bridge must not
      // create an immediate retry loop; the expired data is already hidden locally.
      if (!_busy && _expiryChecked != expires) {
        _expiryChecked = expires;
        _viewTimer = Timer(Duration.zero, () => unawaited(_run(_account.status)));
      }
      return;
    }
    _expiryChecked = null;
    var next = expires;
    final refreshed = _status?.refreshedAt;
    if (_status?.state == FlowAccountState.connected && !(_status?.stale ?? false) && refreshed != null) {
      final staleAt = refreshed + 5 * 60000;
      if (staleAt > now && staleAt < next) next = staleAt;
    }
    _viewTimer = Timer(Duration(milliseconds: next - now), () {
      if (!mounted || !_foreground) return;
      // Age labels change locally; only an expiry edge asks native code to clear
      // its durable record. No network refresh or new login starts from this timer.
      setState(() {});
      _scheduleViewUpdate();
    });
  }

  Future<void> _pushSettings(bool enable) async {
    String message;
    try {
      await const MethodChannel('shop.pushok.flow/push').invokeMethod<void>(enable ? 'enable' : 'disable');
      message = enable ? 'Уведомления аккаунта включены' : 'Уведомления аккаунта отключены';
    } on PlatformException catch (error) {
      message = error.message ?? 'Не удалось изменить уведомления';
    } on MissingPluginException {
      message = 'Для уведомлений требуется обновление Flow';
    }
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message)));
  }

  Future<void> _read() async {
    if (!await _run(_account.status)) return;
    final status = _status;
    if (_guest && _connectRequested && !hasActiveAccount && mounted && _foreground) {
      await _syncShop();
      return;
    }
    if (!mounted || !_foreground || _busy || _clearingAccount != null ||
        _expired || status?.state != FlowAccountState.connected) return;
    final age = _nowMs - (status!.refreshedAt ?? 0);
    if (status.stale || age > 5 * 60000) await _run(_account.refresh);
  }

  Future<bool> _run(Future<FlowAccountStatus> Function() action,
      {_LocalAccountClear? clearing, String? cancellingUserCode}) async {
    if (!mounted || !_foreground || !widget.isAndroid ||
        (_busy && (clearing == null || _clearingAccount != null))) return false;
    final epoch = ++_epoch;
    _poll?.cancel();
    if (clearing != null) _viewTimer?.cancel();
    setState(() {
      _busy = true;
      _error = null;
      if (clearing != null) {
        _clearingAccount = clearing;
        _cancellingUserCode = cancellingUserCode;
      }
    });
    try {
      final status = await action();
      if (!mounted || !_foreground || epoch != _epoch) return false;
      setState(() {
        _status = status;
        final accountId = status.state == FlowAccountState.connected
            ? status.profile?.id : null;
        if (_shopAccountId != accountId) {
          _connectionIntentGeneration++;
          _shopAccountId = accountId;
          if (accountId != null) _guest = false;
          _shopEpoch++;
          _shopBusy = false;
          _shopSyncState = 'idle';
          _shopError = null;
          _shopBindingErrorCode = null;
          _shopAutomaticCooldown?.cancel();
          _shopRateLimitCooldown?.cancel();
          _shopPendingPoll?.cancel();
        }
        // Keep identity/code hidden until native code confirms a durable local
        // clear. A failed store is fail-closed in memory but its disk state is
        // uncertain; it must not be presented as a completed logout.
        if (_clearingAccount != null && !status.busy &&
            status.state == FlowAccountState.signedOut &&
            !status.recoveryAvailable && status.errorCode != 'FLOW_STORE_UNAVAILABLE') {
          _clearingAccount = null;
          _cancellingUserCode = null;
        } else if (_clearingAccount == _LocalAccountClear.recoverAccount &&
            !status.recoveryAvailable &&
            (!status.busy || status.errorCode == 'FLOW_RECOVERY_NOT_REQUIRED')) {
          // A newer healthy login can reject an old recovery request, even
          // while its own network operation is still busy. Keep that login.
          _clearingAccount = null;
          _cancellingUserCode = null;
        } else if (clearing == _LocalAccountClear.cancelLogin &&
            !status.busy && status.errorCode == 'FLOW_INTERRUPTED') {
          // The qualified cancel was rejected because native state has moved
          // on. Show that authoritative state and its interruption message;
          // retrying the old public code cannot cancel a newer login.
          _clearingAccount = null;
          _cancellingUserCode = null;
        }
      });
      widget.onAccountChanged?.call(hasActiveAccount);
      return true;
    } catch (error) {
      if (!mounted || !_foreground || epoch != _epoch) return false;
      setState(() => _error = flowAccountErrorMessage(error));
      return false;
    } finally {
      if (mounted && epoch == _epoch) {
        setState(() => _busy = false);
        _schedulePoll();
        _scheduleViewUpdate();
        if (_foreground && _status?.state == FlowAccountState.connected &&
            _status?.profile != null && _clearingAccount == null) {
          unawaited(_readShopSettings(automatic: true));
        }
      }
    }
  }

  Future<void> _readShopSettings({bool automatic = false}) async {
    if (!mounted || !_foreground || !widget.isAndroid || _shopBusy ||
        _status?.state != FlowAccountState.connected || _status?.profile == null ||
        _clearingAccount != null) return;
    final accountId = _status!.profile!.id;
    final epoch = ++_shopEpoch;
    try {
      final value = await _shop.status();
      if (!mounted || !_foreground || epoch != _shopEpoch ||
          _status?.profile?.id != accountId) return;
      setState(() {
        _shopAutoSync = value.shopAutoSyncEnabled;
        _shopSyncState = value.shopSyncState;
      });
      if (automatic && (value.shopAutoSyncEnabled || _connectRequested)) {
        unawaited(_syncShop(automatic: !_connectRequested));
      }
    } catch (_) {
      // On old APKs the channel may be absent; this read must not affect login.
      // Explicit sync will report a useful error and keeps the account intact.
    }
  }

  // A new WGDashboard peer is provisioned asynchronously. Keep checking a
  // pending claim on this visible screen so a user does not have to reopen Flow.
  // The signed MTProxy ticket is acquired afresh for every attempt; never cache it.
  void _schedulePendingShopPoll() {
    _shopPendingPoll?.cancel();
    if (!mounted || !_foreground || (!_shopAutoSync && !_connectRequested) ||
        _shopSyncState != 'pending' || _shopBusy || _busy ||
        _clearingAccount != null || (!_guest && !hasActiveAccount)) return;
    final accountId = _status?.profile?.id;
    _shopPendingPoll = Timer(Duration(seconds: _guest ? 8 : 45), () {
      if (!mounted || !_foreground || accountId != _status?.profile?.id) return;
      unawaited(_syncShop(automatic: true));
    });
  }

  Future<void> _setShopAutoSync(bool value) async {
    if (!mounted || !_foreground || _shopBusy) return;
    final accountId = _status?.profile?.id;
    final epoch = ++_shopEpoch;
    _shopPendingPoll?.cancel();
    setState(() { _shopBusy = true; _shopError = null; });
    try {
      final updated = await _shop.setShopAutoSync(value);
      if (!mounted || !_foreground || epoch != _shopEpoch ||
          accountId != _status?.profile?.id) return;
      setState(() {
        _shopAutoSync = updated.shopAutoSyncEnabled;
        _shopSyncState = updated.shopSyncState;
      });
    } catch (error) {
      if (mounted && _foreground && epoch == _shopEpoch) {
        setState(() => _shopError = subscriptionErrorMessage(error));
      }
    } finally {
      if (mounted && epoch == _shopEpoch) {
        setState(() => _shopBusy = false);
        if (value && _shopAutoSync) unawaited(_syncShop(automatic: true));
        else _schedulePendingShopPoll();
      }
    }
  }

  Future<void> _syncShop({bool automatic = false}) async {
    if (!mounted || !_foreground || !widget.isAndroid ||
        _busy || _shopBusy || _clearingAccount != null ||
        (!_guest && !hasActiveAccount)) return;
    final accountId = _status?.profile?.id;
    if (_shopRateLimitCooldown?.isActive ?? false) {
      if (!automatic) {
        setState(() => _shopError = 'Shop ограничил частоту запросов. '
          'Повторим проверку позже без повторного входа.');
      }
      return;
    }
    // Pending retries have their own timer. Ordinary automatic sync uses an
    // elapsed-time gate too, so changing the clock cannot stretch or bypass it.
    if (automatic && !_connectRequested && _shopSyncState != 'pending' &&
        (_shopAutomaticCooldown?.isActive ?? false)) return;
    _shopAutomaticCooldown?.cancel();
    _shopAutomaticCooldown = Timer(const Duration(minutes: 5), () {});
    _shopPendingPoll?.cancel();
    final epoch = ++_shopEpoch;
    setState(() {
      _shopBusy = true;
      _shopError = null;
      _shopBindingErrorCode = null;
    });
    try {
      final status = _guest ? await _shop.syncGuest() : await _shop.syncShop();
      if (!mounted || !_foreground || epoch != _shopEpoch ||
          _status?.profile?.id != accountId) return;
      setState(() {
        _shopSyncState = status.shopSyncState;
        _shopRateLimitCooldown?.cancel();
      });
      if (status.shopSyncState == 'active') {
        if (_connectRequested) {
          _connectRequested = false;
          widget.onReadyToConnect?.call();
        } else {
          widget.onShopSynced?.call();
        }
      } else if (status.shopSyncState != 'pending') {
        _connectRequested = false;
      }
    } catch (error) {
      if (mounted && _foreground && epoch == _shopEpoch) {
        setState(() {
          _shopError = subscriptionErrorMessage(error);
          _shopBindingErrorCode = error is PlatformException &&
                  const {'SHOP_ACCOUNT_CHANGED', 'SHOP_LINK_CHANGED'}.contains(error.code)
              ? error.code : null;
          if (error is PlatformException && error.code == 'SHOP_RATE_LIMITED') {
            _startShopRateLimitCooldown();
          } else {
            _connectRequested = false;
          }
        });
      }
    } finally {
      if (mounted && epoch == _shopEpoch) {
        setState(() => _shopBusy = false);
        if (!(_shopRateLimitCooldown?.isActive ?? false)) _schedulePendingShopPoll();
      }
    }
  }

  void _startShopRateLimitCooldown() {
    _shopPendingPoll?.cancel();
    _shopRateLimitCooldown?.cancel();
    // A rate-limit response has its own retry delay; the ordinary five-minute
    // auto-sync interval must not swallow that scheduled retry.
    _shopAutomaticCooldown?.cancel();
    // Timer deadlines are elapsed-time gates. Wall-clock changes may affect
    // absolute account expiry, but must neither bypass nor extend a cooldown.
    // Keep this gate across pause/resume; its callback never sends in background.
    final accountId = _status?.profile?.id;
    _shopRateLimitCooldown = Timer(const Duration(seconds: 70), () {
      if (!mounted || !_foreground || accountId != _status?.profile?.id ||
          (!_shopAutoSync && !_connectRequested) ||
          (!hasActiveAccount && !_guest) || _shopBusy || _busy ||
          _clearingAccount != null) return;
      unawaited(_syncShop(automatic: true));
    });
  }

  Future<void> _unlinkShop({bool retryAfter = false}) async {
    if (!mounted || !_foreground || _shopBusy) return;
    final accountId = _status?.profile?.id;
    if (accountId == null) return;
    final accepted = await showDialog<bool>(context: context, builder: (context) => AlertDialog(
      title: const Text('Отвязать подключение?'),
      content: SingleChildScrollView(child: Text(
        retryAfter
          ? 'Flow удалит только старое подключение с этого телефона и '
            'попробует получить новое для текущего аккаунта. Сначала отключите VPN. '
            'Подписки и баланс Shop не изменятся. Если старый профиль принадлежит '
            'другому аккаунту, право доступа на новый аккаунт не переносится. '
            'Старые ключи на VPN-сервере не отзываются.'
          : 'Личная подписка будет удалена только с этого телефона. '
            'Остальные серверы и настройки аккаунта сохранятся. '
            'Перед отвязкой отключите туннель. '
            'Это действие не отзывает уже выданный ключ на сервере Shop.'
      )),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(false),
          child: const Text('Отмена')),
        FilledButton(key: const Key('confirm_shop_unlink'),
          onPressed: () => Navigator.of(context).pop(true),
          child: const Text('Отвязать')),
      ],
    ));
    if (accepted != true || !mounted || !_foreground ||
        accountId != _status?.profile?.id || _shopBusy) return;
    final previousBindingError = _shopBindingErrorCode;
    final epoch = ++_shopEpoch;
    var eligibleForRetry = false;
    setState(() {
      _shopBusy = true;
      _shopError = null;
      _shopBindingErrorCode = null;
    });
    try {
      // Native unlink rejects VPN_ACTIVE and never removes a second account.
      final result = await _shop.unlinkShop();
      if (mounted && _foreground && epoch == _shopEpoch &&
          accountId == _status?.profile?.id) {
        _shopPendingPoll?.cancel();
        setState(() {
          _shopSyncState = result.shopSyncState;
          _shopAutoSync = result.shopAutoSyncEnabled;
          _shopAutomaticCooldown?.cancel();
          _shopRateLimitCooldown?.cancel();
          _connectRequested = false;  // A rebind never automatically connects a tunnel.
        });
        eligibleForRetry = retryAfter && hasActiveAccount && !_guest;
        if (!eligibleForRetry) widget.onShopSynced?.call();
      }
    } catch (error) {
      if (mounted && epoch == _shopEpoch) {
        setState(() {
          _shopError = subscriptionErrorMessage(error);
          // Keep the explicit repair available after an Android VPN_ACTIVE
          // refusal; an unrelated failure must not offer destructive repair.
          _shopBindingErrorCode = error is PlatformException &&
                  error.code == 'VPN_ACTIVE'
              ? previousBindingError : null;
        });
      }
    } finally {
      if (mounted && epoch == _shopEpoch) {
        setState(() => _shopBusy = false);
        if (eligibleForRetry && _foreground && accountId == _status?.profile?.id) {
          unawaited(_syncShop()); // One explicit retry, following the user's confirmation.
        }
      }
    }
  }

  String _shopStateText() => switch (_shopSyncState) {
    'active' => 'Личная подписка добавлена. Выберите сервер и нажмите «Подключить».',
    'pending' => 'Сервер готовит подключение. Flow проверит готовность автоматически.',
    'expired' => 'Срок личного подключения истёк. Продлите его в Shop.',
    'revoked' => 'Личное подключение отозвано на сервере.',
    'disabled' => 'Автоматическая выдача доступа пока не включена владельцем Shop.',
    'unavailable' => 'В Shop пока нет доступного подключения для вашего аккаунта.',
    'link_disabled' => 'Личная ссылка отключена в Shop. Включите её в кабинете.',
    _ => 'Получайте действующую подписку Flow без QR-кода.',
  };

  Widget _shopControls(bool enabled) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      const Divider(height: 26),
      const Text('Мои подключения Pushok',
        style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700)),
      const SizedBox(height: 5),
      const Text('Shop выдаёт только ваше личное подключение. '
        'При первом получении подтвердите обмен данными между MTProxy и Shop. '
        'Административные ключи приложению не передаются.',
        style: TextStyle(color: PushokPalette.muted)),
      SwitchListTile.adaptive(
        key: const Key('shop_auto_sync'),
        contentPadding: EdgeInsets.zero,
        title: const Text('Получать подключения автоматически'),
        subtitle: const Text('При входе или возвращении на экран профиля'),
        value: _shopAutoSync,
        onChanged: enabled && !_shopBusy ? (value) =>
          unawaited(_setShopAutoSync(value)) : null,
      ),
      const SizedBox(height: 5),
      FilledButton.icon(
        key: const Key('shop_sync_now'),
        onPressed: enabled && !_shopBusy ? () => unawaited(_syncShop()) : null,
        icon: _shopBusy
            ? const SizedBox(width: 18, height: 18,
                child: CircularProgressIndicator(strokeWidth: 2))
            : const Icon(Icons.sync),
        label: Text(_shopBusy ? 'Получаем личное подключение…' : 'Получить моё подключение'),
      ),
      const SizedBox(height: 7),
      if (_shopError == null) Text(_shopStateText(), key: const Key('shop_sync_state'),
        style: const TextStyle(color: PushokPalette.muted)),
      if (_shopError != null) Padding(padding: const EdgeInsets.only(top: 6),
        child: Text(_shopError!, key: const Key('shop_sync_error'),
          style: const TextStyle(color: PushokPalette.orange))),
      OutlinedButton.icon(
        key: const Key('shop_renew'),
        onPressed: enabled && !_shopBusy ? () => unawaited(_openShop()) : null,
        icon: const Icon(Icons.event_repeat_outlined),
        label: const Text('Продлить через Shop'),
      ),
      TextButton.icon(
        key: const Key('shop_unlink'),
        onPressed: enabled && !_shopBusy ? () => unawaited(_unlinkShop()) : null,
        icon: const Icon(Icons.delete_outline),
        label: const Text('Удалить конфиг из Flow'),
      ),
    ],
  );

  Future<void> _openShop() async {
    if (!mounted || !_foreground || !widget.isAndroid) return;
    try {
      await _shop.openPushokShop();
    } catch (_) {
      if (mounted && _foreground) {
        setState(() => _shopError =
          'Не удалось открыть Shop. Откройте https://pushok.shop/shop/ в браузере.');
      }
    }
  }

  Future<void> _clearAccount(_LocalAccountClear clearing, {String? userCode}) async {
    final cancelCode = userCode ?? _cancellingUserCode;
    if (clearing == _LocalAccountClear.cancelLogin && cancelCode == null) return;
    _connectionIntentGeneration++;
    _shopAutomaticCooldown?.cancel();
    _shopRateLimitCooldown?.cancel();
    _shopPendingPoll?.cancel();
    _connectRequested = false;
    _loginAccount.clear();
    _loginCode.clear();
    _codeNotice = null;
    _manualLogin = false;
    await _run(switch (clearing) {
      _LocalAccountClear.logout => _account.logout,
      _LocalAccountClear.recoverAccount => _account.recoverLocalAccount,
      _LocalAccountClear.cancelLogin => () => _account.cancelLogin(cancelCode!),
    },
      clearing: clearing, cancellingUserCode: cancelCode);
  }

  Future<void> _confirmRecovery() async {
    if (!mounted || !_foreground || _busy || _recoveryDialogOpen ||
        !(_status?.recoveryAvailable ?? false)) return;
    final epoch = _epoch;
    setState(() => _recoveryDialogOpen = true);
    final confirmed = await showDialog<bool>(context: context, builder: (context) => AlertDialog(
      title: const Text('Восстановить вход?'),
      content: const SingleChildScrollView(child: Text(
        'Flow удалит сохранённый вход в аккаунт на этом устройстве. '
        'После восстановления нужно будет снова войти в кабинет MTProxy.\n\n'
        'Аккаунт и баланс в кабинете MTProxy, добавленные серверы и подписки сохранятся.'
      )),
      actions: [
        TextButton(key: const Key('cancel_account_recovery'),
          onPressed: () => Navigator.of(context).pop(false), child: const Text('Отмена')),
        FilledButton(key: const Key('confirm_account_recovery'),
          onPressed: () => Navigator.of(context).pop(true), child: const Text('Восстановить вход')),
      ],
    ));
    if (!mounted) return;
    setState(() => _recoveryDialogOpen = false);
    // Returning from another app refreshes native state. A dialog opened for
    // an older snapshot cannot authorize clearing that refreshed account.
    if (confirmed != true || !_foreground || epoch != _epoch ||
        !(_status?.recoveryAvailable ?? false)) return;
    await _clearAccount(_LocalAccountClear.recoverAccount);
  }

  void _help() {
    showDialog<void>(context: context, builder: (context) => AlertDialog(
      title: const Text('Аккаунт Pushok'),
      content: const SingleChildScrollView(child: Text(
        'Вход использует существующий аккаунт MTProxy. Flow откроет Telegram или кабинет для явного подтверждения. Код можно ввести вручную, если переход недоступен.\n\n'
        'Flow получает имя, роль, признак подтверждения телефона и баланс '
        'кабинета MTProxy. Списание денег и управление рекламой отсюда недоступны. '
        'Сессия действует 12 часов.\n\n'
        'Баланс MTProxy и подключение серверов Flow учитываются отдельно. '
        'Свою подписку можно получить в этом профиле после отдельного согласия. '
        'Серверы можно также добавлять в разделе «Серверы».'
      )),
      actions: [TextButton(onPressed: () => Navigator.of(context).pop(),
        child: const Text('Понятно'))],
    ));
  }

  Widget _walletValue(String title, String amount, String key) => Expanded(
    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Text(title, style: const TextStyle(color: PushokPalette.muted, fontSize: 12)),
      const SizedBox(height: 5),
      FittedBox(fit: BoxFit.scaleDown, alignment: Alignment.centerLeft,
        child: Text(amount, key: ValueKey(key),
          style: const TextStyle(color: PushokPalette.teal, fontSize: 17, fontWeight: FontWeight.w700))),
    ]),
  );

  Widget _profile(FlowAccountProfile profile) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      Row(children: [
        const Icon(Icons.person_outline, size: 30, color: PushokPalette.teal),
        const SizedBox(width: 10),
        Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(profile.displayName, key: const Key('account_display_name'),
            maxLines: 2, overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w700)),
          Text(profile.roleLabel, style: const TextStyle(color: PushokPalette.muted)),
        ])),
        if (profile.phoneVerified) const Tooltip(message: 'Телефон подтверждён в кабинете',
          child: Icon(Icons.verified, color: PushokPalette.glowCyan, size: 22)),
      ]),
      const SizedBox(height: 18),
      const Text('Баланс кабинета MTProxy', style: TextStyle(fontWeight: FontWeight.w600)),
      const SizedBox(height: 10),
      Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
        _walletValue('Рубли', '${formatFlowWalletAmount(profile.wallet.rubles)} ₽', 'account_wallet_rub'),
        const SizedBox(width: 10),
        _walletValue('Бонусы', formatFlowWalletAmount(profile.wallet.bonuses), 'account_wallet_bonus'),
        const SizedBox(width: 10),
        _walletValue('Stars', formatFlowWalletAmount(profile.wallet.stars, fractional: false), 'account_wallet_xtr'),
      ]),
    ],
  );

  Widget _compactHome() {
    final status = _status;
    final pending = _expired ? null : status?.pending;
    final connected = hasActiveAccount;
    final enabled = widget.isAndroid && _foreground && !_busy &&
        _clearingAccount == null && !(status?.busy ?? false);
    final errorCode = _expired
        ? status?.pending != null ? 'FLOW_LOGIN_EXPIRED' : 'FLOW_SESSION_EXPIRED'
        : status?.errorCode;
    final error = _error ?? (errorCode == null ? null : flowAccountErrorMessage(errorCode));
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      // The power button starts login and provisioning. No separate large
      // authorization panel or second required "Get config" tap.
      if (!connected && pending == null && _connectRequested && !_guest && status != null && !status.recoveryAvailable)
        _loginOptions(enabled),
      if (!connected && pending == null && (!_connectRequested || _allowGuest) && status != null && !status.recoveryAvailable &&
          !(_guest && _shopSyncState == 'active'))
        TextButton.icon(
          key: const Key('home_guest_without_telegram'),
          onPressed: enabled && !_shopBusy ? () {
            _connectionIntentGeneration++;
            setState(() { _guest = true; _connectRequested = true; });
            unawaited(_syncShop());
          } : null,
          icon: const Icon(Icons.hourglass_bottom, size: 16),
          label: const Text('Без входа · 7 дней'),
        ),
      if (pending != null && !_guest) PushokPanel(child: _loginForm(pending, enabled, _foreground)),
      if (_busy || _shopBusy) ...[
        // Use a determinate checkpoint until the native operation resolves.
        // An indeterminate ticker would animate forever when Android is waiting
        // for a Telegram/OS response, obscuring a still-usable manual profile.
        const LinearProgressIndicator(value: 0.4, minHeight: 2),
        const SizedBox(height: 8),
        Text(_shopBusy ? 'Проверяем подписку и получаем профиль…'
            : 'Проверяем аккаунт…',
          textAlign: TextAlign.center,
          style: const TextStyle(color: PushokPalette.muted, fontSize: 12)),
      ],
      if (_guest && !connected && !_shopBusy && _shopError == null && _shopSyncState != 'idle')
        Text(switch (_shopSyncState) {
          'active' => 'Гостевой доступ на 7 суток',
          'pending' => 'Готовим гостевое подключение на 7 суток…',
          'expired' => 'Семь суток гостевого доступа закончились.',
          'revoked' => 'Гостевой доступ отозван.',
          _ => 'Гостевой доступ сейчас недоступен.',
        }, textAlign: TextAlign.center),
      if (connected && !_shopBusy && _shopError == null && _shopSyncState != 'idle') ...[
        const SizedBox(height: 6),
        Text(switch (_shopSyncState) {
          'active' => 'Ваше личное подключение готово',
          'pending' => 'Shop создаёт профиль. Подключение появится после выдачи.',
          'expired' => 'Срок подключения истёк. Продлите подписку в Shop.',
          'revoked' => 'Доступ отозван в Shop.',
          'disabled' => 'Автовыдача отключена в Shop. Включить её может разработчик.',
          'unavailable' => 'Для этого аккаунта пока нет активной подписки Shop.',
          'link_disabled' => 'Личная ссылка отключена в Shop.',
          _ => 'Проверяем доступ к Shop…',
        }, key: const Key('home_shop_status'), textAlign: TextAlign.center,
          style: const TextStyle(color: PushokPalette.muted, fontSize: 12)),
      ],
      if (error != null) Text(error, key: const Key('home_auth_error'), textAlign: TextAlign.center,
        style: const TextStyle(color: PushokPalette.orange, fontSize: 12)),
      if (_shopError != null) Text(_shopError!, key: const Key('home_config_error'), textAlign: TextAlign.center,
        style: const TextStyle(color: PushokPalette.orange, fontSize: 12)),
      if (connected && _shopBindingErrorCode != null) ...[
        const SizedBox(height: 8),
        OutlinedButton.icon(
          key: const Key('home_rebind_shop_connection'),
          onPressed: enabled && !_shopBusy
              ? () => unawaited(_unlinkShop(retryAfter: true)) : null,
          icon: const Icon(Icons.link_off),
          label: const Text('Отвязать старое и получить новое подключение')),
      ],
      if (connected && !(_shopBusy || _busy) && _shopSyncState != 'active') ...[
        const SizedBox(height: 6),
        OutlinedButton.icon(
          key: const Key('home_get_config_button'),
          onPressed: enabled ? () => unawaited(_syncShop()) : null,
          icon: const Icon(Icons.refresh),
          label: const Text('Повторить получение конфига')),
      ],
      if (connected && const {'disabled','unavailable','expired','revoked','link_disabled'}
          .contains(_shopSyncState)) ...[
        TextButton.icon(
          key: const Key('home_open_shop'),
          onPressed: enabled ? openRenewal : null,
          icon: const Icon(Icons.open_in_new),
          label: const Text('Проверить подписку в Shop')),
      ],
    ]);
  }

  @override
  Widget build(BuildContext context) {
    if (widget.compactHome) return _compactHome();
    final status = _status;
    final expired = _expired;
    final pending = expired ? null : status?.pending;
    final connected = status?.state == FlowAccountState.connected && !expired;
    final stale = (status?.stale ?? false) || (connected &&
      _nowMs - (status?.refreshedAt ?? 0) >= 5 * 60000);
    final clearing = _clearingAccount;
    final recoveryAvailable = status?.recoveryAvailable ?? false;
    final enabled = widget.isAndroid && _foreground && !_busy &&
        !_recoveryDialogOpen && clearing == null && !(status?.busy ?? false);
    // Cancellation/logout supersede reads and polling in the native authority.
    // Only another local-clear request remains blocked until its own reply.
    final canClear = widget.isAndroid && _foreground && !(_busy && clearing != null);
    final errorCode = expired
      ? status?.pending != null ? 'FLOW_LOGIN_EXPIRED' : 'FLOW_SESSION_EXPIRED'
      : status?.errorCode;
    final error = _error ?? (errorCode == null ? null : flowAccountErrorMessage(errorCode));
    return PushokPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      Row(children: [
        const Expanded(child: Text('Аккаунт Pushok',
          style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700))),
        IconButton(key: const Key('account_info'), onPressed: _help,
          tooltip: 'Об аккаунте', icon: const Icon(Icons.info_outline, color: PushokPalette.teal)),
      ]),
      const SizedBox(height: 8),
      if (!widget.isAndroid)
        const Text('Вход доступен в приложении для Android.', style: TextStyle(color: PushokPalette.muted))
      else if (clearing != null) ...[
        Text(switch ((clearing, _busy)) {
          (_LocalAccountClear.logout, true) => 'Выходим из аккаунта…',
          (_LocalAccountClear.logout, false) => 'Выход ещё не подтверждён.',
          (_LocalAccountClear.cancelLogin, true) => 'Отменяем вход…',
          (_LocalAccountClear.cancelLogin, false) => 'Отмена входа ещё не подтверждена.',
          (_LocalAccountClear.recoverAccount, true) => 'Восстанавливаем вход…',
          (_LocalAccountClear.recoverAccount, false) => 'Восстановление ещё не подтверждено.',
        },
          key: const Key('flow_account_clearing'), style: const TextStyle(color: PushokPalette.muted)),
        if (!_busy && (!recoveryAvailable || clearing == _LocalAccountClear.recoverAccount)) TextButton(
          key: const Key('retry_flow_account_clear'),
          onPressed: canClear ? () => unawaited(_clearAccount(clearing)) : null,
          child: Text(switch (clearing) {
            _LocalAccountClear.logout => 'Повторить выход',
            _LocalAccountClear.cancelLogin => 'Повторить отмену',
            _LocalAccountClear.recoverAccount => 'Повторить восстановление',
          })),
      ]
      else if (recoveryAvailable)
        const Text('Чтобы снова подключить аккаунт MTProxy, восстановите вход на этом устройстве.',
          key: Key('flow_account_recovery_needed'), style: TextStyle(color: PushokPalette.muted))
      else if (status == null && _busy)
        const Padding(padding: EdgeInsets.symmetric(vertical: 12),
          child: Center(child: CircularProgressIndicator()))
      else if (connected) ...[
        if (status!.profile != null) _profile(status.profile!)
        else const Text('Аккаунт подключён. Обновите профиль, чтобы получить данные кабинета.'),
        if (stale) const Padding(padding: EdgeInsets.only(top: 10),
          child: Text('Показаны сохранённые данные. Требуется обновление.',
            key: Key('account_stale'), style: TextStyle(color: PushokPalette.muted))),
        const SizedBox(height: 12),
        Wrap(spacing: 10, runSpacing: 6, children: [
          OutlinedButton.icon(key: const Key('refresh_flow_account'),
            onPressed: enabled ? () => unawaited(_run(_account.refresh)) : null,
            icon: const Icon(Icons.refresh), label: const Text('Обновить профиль')),
          TextButton.icon(key: const Key('logout_flow_account'),
            onPressed: canClear ? () => unawaited(_clearAccount(_LocalAccountClear.logout)) : null,
            icon: const Icon(Icons.logout), label: const Text('Выйти')),
        ]),
        if (status.profile != null) ...[
          PopupMenuButton<bool>(
            enabled: enabled,
            onSelected: (value) => unawaited(_pushSettings(value)),
            itemBuilder: (_) => const [
              PopupMenuItem(value: true, child: Text('Включить уведомления')),
              PopupMenuItem(value: false, child: Text('Отключить уведомления')),
            ],
            child: const ListTile(leading: Icon(Icons.notifications_outlined), title: Text('Уведомления аккаунта')),
          ),
          _shopControls(enabled),
        ],
      ] else if (pending != null)
        _loginForm(pending, enabled, canClear)
      else
        _loginOptions(enabled && status != null),
      if (recoveryAvailable && clearing != _LocalAccountClear.recoverAccount) ...[
        const SizedBox(height: 12),
        FilledButton.icon(key: const Key('recover_flow_account'),
          onPressed: _foreground && !_busy && !_recoveryDialogOpen && !(status?.busy ?? false)
            ? () => unawaited(_confirmRecovery()) : null,
          icon: const Icon(Icons.restart_alt), label: const Text('Восстановить вход')),
      ],
      if (_busy && status != null) const Padding(padding: EdgeInsets.only(top: 8),
        child: LinearProgressIndicator(minHeight: 2)),
      if (error != null) ...[
        const SizedBox(height: 10),
        Text(error, key: const Key('flow_account_error'), style: const TextStyle(color: PushokPalette.orange)),
        if (status == null) TextButton(onPressed: enabled ? () => unawaited(_read()) : null,
          child: const Text('Повторить')),
      ],
      const SizedBox(height: 12),
      OutlinedButton.icon(key: const Key('open_pushok_account'),
        onPressed: _foreground ? widget.onOpenCabinet : null,
        icon: const Icon(Icons.open_in_new), label: const Text('Открыть кабинет MTProxy')),
      TextButton.icon(key: const Key('open_pushok_hub'),
        onPressed: _foreground ? widget.onOpenHub : null,
        icon: const Icon(Icons.hub_outlined),
        label: const Text('Pushok · ${FlowSubscriptions.hubUsername}')),
    ]));
  }
}
