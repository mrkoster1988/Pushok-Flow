import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:pushok_flow/ui/account_card.dart';

const _accountChannel = MethodChannel('shop.pushok.flow/account');
const _subscriptionChannel = MethodChannel('shop.pushok.flow/subscriptions');

Map<String, Object?> _connectedAccount() {
  final now = DateTime.now().millisecondsSinceEpoch;
  return {
    'state': 'connected',
    'busy': false,
    'errorCode': null,
    'pending': null,
    'recoveryAvailable': false,
    'stale': false,
    'sessionExpiresAt': now + 43200000,
    'refreshedAt': now,
    'profile': {
      'id': '10000000-0000-4000-8000-000000000001',
      'displayName': 'Test',
      'role': 'user',
      'phoneVerified': true,
      'wallet': {'RUB': 0, 'BONUS': 0, 'XTR': 0},
    },
  };
}

Map<String, Object?> _shopState(String state) => {
  'subscriptions': <Object>[],
  'automaticUpdatesEnabled': false,
  'shopAutoSyncEnabled': false,
  'shopSyncState': state,
  'busy': false,
  'errorCode': null,
  'refreshErrors': <String, String>{},
};

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  var syncCalls = 0;
  var preferenceWrites = 0;
  var unlinkCalls = 0;
  var shopOpenCalls = 0;
  var shopState = 'idle';

  setUp(() {
    syncCalls = 0;
    preferenceWrites = 0;
    unlinkCalls = 0;
    shopOpenCalls = 0;
    shopState = 'idle';
    messenger.setMockMethodCallHandler(_accountChannel, (call) async {
      if (call.method == 'status' || call.method == 'refresh') {
        return _connectedAccount();
      }
      throw MissingPluginException(call.method);
    });
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        expect(call.arguments, isNull,
            reason: 'Personal tickets and config URLs stay inside native Android.');
        syncCalls++;
        shopState = syncCalls == 1 ? 'pending' : 'active';
        return _shopState(shopState);
      }
      if (call.method == 'setShopAutoSync') {
        preferenceWrites++;
        throw StateError('Manual get-config cannot change a saved preference.');
      }
      if (call.method == 'openPushokShop') {
        expect(call.arguments, isNull,
            reason: 'Shop URLs and personal tokens must never leave native Android.');
        shopOpenCalls++;
        return true;
      }
      if (call.method == 'unlinkShop') {
        expect(call.arguments, isNull);
        unlinkCalls++;
        shopState = 'idle';
        return _shopState(shopState);
      }
      throw MissingPluginException(call.method);
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(_accountChannel, null);
    messenger.setMockMethodCallHandler(_subscriptionChannel, null);
  });

  Future<void> pumpReplies(WidgetTester tester) async {
    for (var i = 0; i < 6; i++) await tester.pump();
  }

  Future<void> resumeCard(WidgetTester tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await pumpReplies(tester);
  }

  testWidgets('Get config syncs immediately without opting into background sync',
      (tester) async {
    var successfulCallbacks = 0;
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
        isAndroid: true,
        compactHome: true,
        onShopSynced: () => successfulCallbacks++,
      ))),
    ));
    for (var i = 0; i < 5; i++) {
      await tester.pump();
    }
    final receive = find.byKey(const Key('home_get_config_button'));
    expect(receive, findsOneWidget);
    expect(tester.widget<OutlinedButton>(receive).onPressed, isNotNull);
    expect(syncCalls, 0);
    expect(preferenceWrites, 0);

    await tester.tap(receive);
    await tester.pump();
    await tester.pump();
    expect(syncCalls, 1, reason: 'First tap must make the native Shop request.');
    expect(preferenceWrites, 0);
    expect(find.textContaining('Shop создаёт профиль'), findsOneWidget);

    // Automatic polling must remain disabled if the user opted out.
    await tester.pump(const Duration(seconds: 90));
    expect(syncCalls, 1);
    await tester.tap(receive);
    await tester.pump();
    await tester.pump();
    expect(syncCalls, 2);
    expect(preferenceWrites, 0);
    expect(successfulCallbacks, 1);
    expect(find.text('Ваше личное подключение готово'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
  });


  testWidgets('A signed-out phone chooses the guest connection explicitly', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    var claims = 0;
    var ready = 0;
    final accountCalls = <String>[];
    messenger.setMockMethodCallHandler(_accountChannel, (call) async {
      accountCalls.add(call.method);
      if (call.method == 'beginLogin') {
        final now = DateTime.now().millisecondsSinceEpoch;
        return {'state':'pending','busy':false,'errorCode':null,
          'pending':{'userCode':'2345ABCDEFGH','expiresAt':now+300000,'nextPollAt':now+60000},
          'recoveryAvailable':false,'stale':false,'sessionExpiresAt':null,
          'refreshedAt':null,'profile':null};
      }
      return {'state':'signed_out','busy':false,'errorCode':null,'pending':null,
        'recoveryAvailable':false,'stale':false,'sessionExpiresAt':null,'refreshedAt':null,'profile':null};
    });
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'hasTelegram') return false;
      if (call.method == 'syncGuest') return _shopState(++claims == 1 ? 'pending' : 'active');
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
      key:key, isAndroid:true, compactHome:true, onReadyToConnect:()=>ready++))));
    for (var i=0;i<4;i++) await tester.pump();
    key.currentState!.requestConnection(allowGuest:true);
    await pumpReplies(tester);
    expect(claims, 0);
    await tester.tap(find.byKey(const Key('home_guest_without_telegram')));
    for (var i=0;i<5;i++) await tester.pump();
    expect(claims,1);
    expect(find.textContaining('Готовим гостевое'),findsOneWidget);
    await tester.pump(const Duration(seconds:8));
    for (var i=0;i<4;i++) await tester.pump();
    expect(ready,1);
    expect(accountCalls, isNot(contains('beginLogin')));
    expect(find.byKey(const Key('begin_flow_login')), findsOneWidget,
      reason: 'A guest session must still offer the in-app account login.');
    await tester.tap(find.byKey(const Key('begin_flow_login')));
    await pumpReplies(tester);
    expect(accountCalls, contains('beginLogin'));
    expect(find.byKey(const Key('flow_login_account')), findsOneWidget);
    expect(find.byKey(const Key('open_pushok_account')), findsNothing);
    expect(find.byKey(const Key('open_pushok_hub')), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('An installed Telegram without connectivity can use the same guest trial', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    var claims = 0;
    var ready = 0;
    final accountCalls = <String>[];
    messenger.setMockMethodCallHandler(_accountChannel, (call) async {
      accountCalls.add(call.method);
      return {'state':'signed_out','busy':false,'errorCode':null,'pending':null,
        'recoveryAvailable':false,'stale':false,'sessionExpiresAt':null,'refreshedAt':null,'profile':null};
    });
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'hasTelegram') return true;
      if (call.method == 'syncGuest') return _shopState(++claims == 1 ? 'pending' : 'active');
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
      key:key, isAndroid:true, compactHome:true, onReadyToConnect:()=>ready++))));
    for (var i=0;i<4;i++) await tester.pump();
    await tester.tap(find.byKey(const Key('home_guest_without_telegram')));
    for (var i=0;i<5;i++) await tester.pump();
    expect(claims,1);
    expect(find.textContaining('Готовим гостевое'),findsOneWidget);
    await tester.pump(const Duration(seconds:8));
    for (var i=0;i<4;i++) await tester.pump();
    expect(ready,1);
    expect(accountCalls, isNot(contains('beginLogin')));
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Power offers inline account login and continues after code verification',
      (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    var phase = 'signed_out';
    var begins = 0;
    var opened = 0;
    var ready = 0;
    var requests = 0;
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_accountChannel, (call) async {
      requests++;
      if (call.method == 'openLogin') {
        opened++;
        return null;
      }
      final now = DateTime.now().millisecondsSinceEpoch;
      if (call.method == 'beginLogin') {
        begins++;
        phase = 'pending';
      }
      if (call.method == 'sendLoginCode') expect(call.arguments, {'account': '@fixture'});
      if (call.method == 'confirmLoginCode') {
        expect(call.arguments, {'code': '01234567'});
        phase = 'connected';
      }
      if (phase == 'connected') return _connectedAccount();
      return {
        'state': phase, 'busy': false, 'errorCode': null,
        'pending': phase == 'pending'
          ? {'userCode': '2345ABCDEFGH', 'expiresAt': now + 300000,
             'nextPollAt': now + 60000} : null,
        'recoveryAvailable': false, 'stale': false,
        'sessionExpiresAt': null, 'refreshedAt': null, 'profile': null,
      };
    });
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        shopState = 'active';
        return _shopState(shopState);
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(
      body: PushokAccountCard(key: key, isAndroid: true, compactHome: true,
        onReadyToConnect: () => ready++),
    )));
    for (var i = 0; i < 5; i++) await tester.pump();
    expect(begins, 0);
    expect(syncCalls, 0);
    key.currentState!.requestConnection();
    for (var i = 0; i < 4; i++) await tester.pump();
    expect(begins, 0);
    expect(find.byKey(const Key('flow_login_link')), findsNothing);
    expect(find.byKey(const Key('open_pushok_account')), findsNothing);
    await tester.tap(find.byKey(const Key('begin_flow_login')));
    await pumpReplies(tester);
    expect(begins, 1);
    expect(opened, 0);
    expect(syncCalls, 0);
    await tester.enterText(find.byKey(const Key('flow_login_account')), '@fixture');
    await tester.tap(find.text('Получить код'));
    await pumpReplies(tester);
    await tester.enterText(find.byKey(const Key('flow_login_otp')), '01234567');
    await tester.tap(find.text('Подтвердить вход'));
    await pumpReplies(tester);
    expect(requests, greaterThan(0));
    expect(opened, 0);
    expect(syncCalls, 1, reason: 'Approved identity automatically fetches Shop feed.');
    expect(ready, 1, reason: 'The large power button may connect only after a verified feed.');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Shop rate limit never launches another exchange during the cooldown',
      (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        throw PlatformException(code: 'SHOP_RATE_LIMITED');
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(
      body: PushokAccountCard(key: key, isAndroid: true, compactHome: true),
    )));
    for (var i = 0; i < 5; i++) await tester.pump();
    key.currentState!.requestConnection();
    for (var i = 0; i < 4; i++) await tester.pump();
    expect(syncCalls, 1);
    key.currentState!.requestConnection();
    for (var i = 0; i < 3; i++) await tester.pump();
    expect(syncCalls, 1);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  for (final shift in const [Duration(hours: -1), Duration(hours: 1)]) {
    testWidgets('Shop rate-limit retry uses elapsed time after wall-clock shift $shift', (tester) async {
      final key = GlobalKey<PushokAccountCardState>();
      final account = _connectedAccount();
      var now = DateTime.now();
      var ready = 0;
      messenger.setMockMethodCallHandler(_accountChannel, (call) async => account);
      messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
        if (call.method == 'status') return _shopState(shopState);
        if (call.method == 'syncShop') {
          syncCalls++;
          if (syncCalls == 1) throw PlatformException(code: 'SHOP_RATE_LIMITED');
          shopState = 'active';
          return _shopState(shopState);
        }
        throw MissingPluginException(call.method);
      });
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
        key: key, isAndroid: true, compactHome: true, now: () => now,
        onReadyToConnect: () => ready++))));
      await pumpReplies(tester);
      key.currentState!.requestConnection();
      await pumpReplies(tester);
      expect(syncCalls, 1);
      now = now.add(shift);
      key.currentState!.requestConnection();
      await pumpReplies(tester);
      expect(syncCalls, 1, reason: 'Moving the clock forward cannot bypass the gate.');
      now = now.add(const Duration(seconds: 69));
      await tester.pump(const Duration(seconds: 69));
      expect(syncCalls, 1);
      now = now.add(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
      await pumpReplies(tester);
      expect(syncCalls, 2, reason: 'Moving the clock back cannot extend the 70-second gate.');
      expect(ready, 1);
      await tester.pumpWidget(const SizedBox.shrink());
    });

    testWidgets('Automatic Shop interval survives clock shift and pause/resume $shift', (tester) async {
      final account = _connectedAccount();
      var now = DateTime.now();
      messenger.setMockMethodCallHandler(_accountChannel, (call) async => account);
      messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
        if (call.method == 'syncShop') {
          syncCalls++;
          shopState = 'active';
        } else if (call.method != 'status') {
          throw MissingPluginException(call.method);
        }
        return {..._shopState(shopState), 'shopAutoSyncEnabled': true};
      });
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
        isAndroid: true, compactHome: true, now: () => now))));
      await pumpReplies(tester);
      expect(syncCalls, 1);
      now = now.add(shift);
      await resumeCard(tester);
      expect(syncCalls, 1);
      now = now.add(const Duration(minutes: 4, seconds: 59));
      await tester.pump(const Duration(minutes: 4, seconds: 59));
      await resumeCard(tester);
      expect(syncCalls, 1);
      now = now.add(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
      await resumeCard(tester);
      expect(syncCalls, 2, reason: 'A new foreground refresh is eligible after five elapsed minutes.');
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('An automatic rate-limit retry is not swallowed by the ordinary five-minute interval', (tester) async {
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'syncShop') {
        syncCalls++;
        if (syncCalls == 1) throw PlatformException(code: 'SHOP_RATE_LIMITED');
        shopState = 'active';
      } else if (call.method != 'status') {
        throw MissingPluginException(call.method);
      }
      return {..._shopState(shopState), 'shopAutoSyncEnabled': true};
    });
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: PushokAccountCard(
      isAndroid: true, compactHome: true))));
    await pumpReplies(tester);
    expect(syncCalls, 1);
    await tester.pump(const Duration(seconds: 70));
    await pumpReplies(tester);
    expect(syncCalls, 2);
    expect(find.text('Ваше личное подключение готово'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Rate-limit cooldown starts when the delayed response arrives', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    final first = Completer<Object?>();
    var now = DateTime.now();
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        if (syncCalls == 1) return first.future;
        shopState = 'active';
        return _shopState(shopState);
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
      key: key, isAndroid: true, compactHome: true, now: () => now))));
    await pumpReplies(tester);
    key.currentState!.requestConnection();
    await pumpReplies(tester);
    now = now.add(const Duration(seconds: 30));
    await tester.pump(const Duration(seconds: 30));
    first.completeError(PlatformException(code: 'SHOP_RATE_LIMITED'));
    await pumpReplies(tester);
    now = now.add(const Duration(seconds: 69));
    await tester.pump(const Duration(seconds: 69));
    expect(syncCalls, 1);
    now = now.add(const Duration(seconds: 1));
    await tester.pump(const Duration(seconds: 1));
    await pumpReplies(tester);
    expect(syncCalls, 2);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Rate-limit gate persists in background and retries only on return', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    var ready = 0;
    var now = DateTime.now();
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        if (syncCalls == 1) throw PlatformException(code: 'SHOP_RATE_LIMITED');
        shopState = 'active';
        return _shopState(shopState);
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: PushokAccountCard(
      key: key, isAndroid: true, compactHome: true, now: () => now,
      onReadyToConnect: () => ready++))));
    await pumpReplies(tester);
    key.currentState!.requestConnection();
    await pumpReplies(tester);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    now = now.add(const Duration(seconds: 90));
    await tester.pump(const Duration(seconds: 90));
    expect(syncCalls, 1);
    expect(ready, 0);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await pumpReplies(tester);
    expect(syncCalls, 2);
    expect(ready, 1);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Logout cancels a scheduled Shop retry and invalidates the ready continuation', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    var signedOut = false;
    messenger.setMockMethodCallHandler(_accountChannel, (call) async {
      if (call.method == 'logout') signedOut = true;
      if (!signedOut) return _connectedAccount();
      return {'state': 'signed_out', 'busy': false, 'errorCode': null, 'pending': null,
        'recoveryAvailable': false, 'stale': false, 'sessionExpiresAt': null,
        'refreshedAt': null, 'profile': null};
    });
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return {..._shopState(shopState), 'shopAutoSyncEnabled': true};
      if (call.method == 'syncShop') {
        syncCalls++;
        throw PlatformException(code: 'SHOP_RATE_LIMITED');
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: SingleChildScrollView(
      child: PushokAccountCard(key: key, isAndroid: true)))));
    await pumpReplies(tester);
    expect(syncCalls, 1);
    final generation = key.currentState!.connectionIntentGeneration;
    final logout = find.byKey(const Key('logout_flow_account'));
    await tester.ensureVisible(logout);
    await tester.tap(logout);
    await pumpReplies(tester);
    expect(signedOut, isTrue);
    expect(key.currentState!.connectionIntentGeneration, greaterThan(generation));
    await tester.pump(const Duration(seconds: 90));
    expect(syncCalls, 1);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Compact home has no authorization/delete/renewal controls', (tester) async {
    final key = GlobalKey<PushokAccountCardState>();
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
        key: key, isAndroid: true, compactHome: true,
      ))),
    ));
    for (var i = 0; i < 5; i++) await tester.pump();
    expect(find.byKey(const Key('home_authorize_button')), findsNothing);
    expect(find.byKey(const Key('home_delete_config')), findsNothing);
    expect(find.byKey(const Key('home_renew_subscription')), findsNothing);
    key.currentState!.openRenewal();
    await tester.pump();
    expect(shopOpenCalls, 1);
    expect(syncCalls, 0);
    expect(unlinkCalls, 0);
    expect(preferenceWrites, 0);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Deletion stays in Settings, preserves the account and stops autoimport',
      (tester) async {
    shopState = 'active';
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
        isAndroid: true, compactHome: false,
      ))),
    ));
    for (var i = 0; i < 5; i++) await tester.pump();
    final remove = find.byKey(const Key('shop_unlink'));
    await tester.ensureVisible(remove);
    await tester.tap(remove);
    await tester.pump();
    expect(find.text('Отвязать подключение?'), findsOneWidget);
    expect(unlinkCalls, 0);
    await tester.tap(find.byKey(const Key('confirm_shop_unlink')));
    await tester.pump();
    await tester.pump();
    expect(unlinkCalls, 1);
    expect(preferenceWrites, 0);
    expect(syncCalls, 0);
    expect(find.text('Аккаунт Pushok'), findsOneWidget,
      reason: 'Local deletion must preserve account sign-in.');
    await tester.pump(const Duration(seconds: 90));
    expect(syncCalls, 0, reason: 'Do not auto-import an explicitly deleted config.');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  for (final mismatch in const ['SHOP_ACCOUNT_CHANGED', 'SHOP_LINK_CHANGED']) {
    testWidgets('Home rebind for $mismatch requires confirmation and retries once',
        (tester) async {
      messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
        if (call.method == 'status') return _shopState(shopState);
        if (call.method == 'syncShop') {
          expect(call.arguments, isNull);
          syncCalls++;
          if (syncCalls == 1) throw PlatformException(code: mismatch);
          shopState = 'active';
          return _shopState(shopState);
        }
        if (call.method == 'unlinkShop') {
          expect(call.arguments, isNull);
          unlinkCalls++;
          shopState = 'idle';
          return _shopState(shopState);
        }
        throw MissingPluginException(call.method);
      });
      await tester.pumpWidget(MaterialApp(
        home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
          isAndroid: true, compactHome: true,
        ))),
      ));
      await pumpReplies(tester);
      expect(find.byKey(const Key('home_rebind_shop_connection')), findsNothing);
      await tester.tap(find.byKey(const Key('home_get_config_button')));
      await pumpReplies(tester);
      expect(syncCalls, 1);
      expect(find.byKey(const Key('home_rebind_shop_connection')), findsOneWidget);
      expect(unlinkCalls, 0, reason: 'Mismatch alone must never clear a binding.');
      await tester.tap(find.byKey(const Key('home_rebind_shop_connection')));
      await tester.pump();
      expect(find.text('Отвязать подключение?'), findsOneWidget);
      expect(find.textContaining('Подписки и баланс Shop не изменятся.'), findsOneWidget);
      await tester.tap(find.text('Отмена'));
      await pumpReplies(tester);
      expect(unlinkCalls, 0);
      expect(syncCalls, 1);

      await tester.tap(find.byKey(const Key('home_rebind_shop_connection')));
      await tester.pump();
      await tester.tap(find.byKey(const Key('confirm_shop_unlink')));
      await pumpReplies(tester);
      expect(unlinkCalls, 1);
      expect(syncCalls, 2, reason: 'Exactly one fresh Shop sync after confirmed unlink.');
      expect(preferenceWrites, 0);
      expect(find.byKey(const Key('home_config_error')), findsNothing);
      expect(find.byKey(const Key('home_rebind_shop_connection')), findsNothing);
      expect(find.text('Ваше личное подключение готово'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('Native VPN_ACTIVE rejection preserves old binding, never retries',
      (tester) async {
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        throw PlatformException(code: 'SHOP_ACCOUNT_CHANGED');
      }
      if (call.method == 'unlinkShop') {
        unlinkCalls++;
        throw PlatformException(code: 'VPN_ACTIVE');
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
        isAndroid: true, compactHome: true,
      ))),
    ));
    await pumpReplies(tester);
    await tester.tap(find.byKey(const Key('home_get_config_button')));
    await pumpReplies(tester);
    await tester.tap(find.byKey(const Key('home_rebind_shop_connection')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('confirm_shop_unlink')));
    await pumpReplies(tester);
    expect(unlinkCalls, 1);
    expect(syncCalls, 1, reason: 'No retry when Android reports VPN_ACTIVE.');
    expect(find.textContaining('отключите подключение Flow'), findsOneWidget);
    expect(find.byKey(const Key('home_rebind_shop_connection')), findsOneWidget,
      reason: 'Repair remains available after the user turns the VPN off.');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('Unrelated Shop failures never offer local binding deletion',
      (tester) async {
    messenger.setMockMethodCallHandler(_subscriptionChannel, (call) async {
      if (call.method == 'status') return _shopState(shopState);
      if (call.method == 'syncShop') {
        syncCalls++;
        throw PlatformException(code: 'SHOP_NETWORK_ERROR');
      }
      throw MissingPluginException(call.method);
    });
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PushokAccountCard(
        isAndroid: true, compactHome: true,
      ))),
    ));
    await pumpReplies(tester);
    await tester.tap(find.byKey(const Key('home_get_config_button')));
    await pumpReplies(tester);
    expect(find.byKey(const Key('home_config_error')), findsOneWidget);
    expect(find.byKey(const Key('home_rebind_shop_connection')), findsNothing);
    expect(unlinkCalls, 0);
    await tester.pumpWidget(const SizedBox.shrink());
  });

}
