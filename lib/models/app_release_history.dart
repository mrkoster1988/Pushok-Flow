import 'app_version.dart';

/// Plain-text descriptions only. Download eligibility and verification remain
/// native responsibilities; invalid optional notes never block an update.
class AppReleaseNotes {
  const AppReleaseNotes({required this.versionName, required this.versionCode,
    required this.changes, this.publishedOn});

  final String versionName;
  final int versionCode;
  final List<String> changes;
  final String? publishedOn;

  bool matches(String version, int build) =>
      versionName == version && versionCode == build;

  static AppReleaseNotes? fromPlatform(Object? value, {
    required String expectedVersion, required int expectedBuild,
  }) {
    if (value is! Map) return null;
    final version = value['versionName'];
    final build = value['versionCode'];
    final changes = value['changes'];
    final publishedOn = value['publishedOn'];
    if (version != expectedVersion || build is! int || build != expectedBuild ||
        changes is! List || changes.isEmpty || changes.length > 8) return null;
    final plainChanges = <String>[];
    var totalLength = 0;
    for (final change in changes) {
      if (change is! String || change.length > 600 || change.trim().isEmpty ||
          !_isPlainReleaseText(change)) return null;
      totalLength += change.length;
      if (totalLength > 4000) return null;
      plainChanges.add(change.trim());
    }
    if (publishedOn != null) {
      if (publishedOn is! String || !RegExp(r'^\d{4}-\d{2}-\d{2}$').hasMatch(publishedOn)) return null;
      final date = DateTime.tryParse(publishedOn);
      if (date == null || date.year.toString().padLeft(4, '0') != publishedOn.substring(0, 4) ||
          date.month.toString().padLeft(2, '0') != publishedOn.substring(5, 7) ||
          date.day.toString().padLeft(2, '0') != publishedOn.substring(8, 10)) return null;
    }
    return AppReleaseNotes(versionName: expectedVersion, versionCode: expectedBuild,
      changes: List.unmodifiable(plainChanges), publishedOn: publishedOn as String?);
  }
}

bool _isPlainReleaseText(String text) {
  for (var index = 0; index < text.length; index++) {
    final unit = text.codeUnitAt(index);
    if (unit < 32 || unit == 127 || (unit >= 0x202a && unit <= 0x202e) ||
        (unit >= 0x2066 && unit <= 0x2069)) return false;
    if (unit >= 0xd800 && unit <= 0xdbff) {
      if (++index >= text.length) return false;
      final next = text.codeUnitAt(index);
      if (next < 0xdc00 || next > 0xdfff) return false;
    } else if (unit >= 0xdc00 && unit <= 0xdfff) {
      return false;
    }
  }
  return true;
}

/// Bundled descriptions stay readable offline. Keep the installed release
/// aligned; do not turn test results or publication plans into claims.
const bundledAppReleaseHistory = <AppReleaseNotes>[
  AppReleaseNotes(versionName: appVersionName, versionCode: appVersionCode, changes: [
    'Если вы уже запросили код и снова открыли Flow, приложение сразу покажет поле для ввода кода, пока запрос действует.',
    'Если срок запроса закончился во время отправки, Flow откроет поле для нового кода.',
  ]),
  AppReleaseNotes(versionName: '2.0.24', versionCode: 89, changes: [
    'Вход по коду Pushok проходит внутри Flow — без открытия Telegram или браузера.',
    'QR-код и личная ссылка больше не смешаны с авторизацией. Если код не пришёл, можно указать другой аккаунт в Flow.',
    'Гостевой доступ на 7 дней отделён от входа в аккаунт; после гостевого подключения доступен вход в аккаунт.',
    'Бессрочная подписка отображается как «Без срока», без даты 9999 года.',
    'Кнопка VPN Mini App по-прежнему открывает Flow и запускает выбранную подписку.',
  ]),
  AppReleaseNotes(versionName: '2.0.23', versionCode: 88, changes: [
    'Кнопка «Подключить» в VPN Mini App открывает Flow, выбирает профиль вашей подписки и запускает VPN.',
    'Если Android впервые запрашивает разрешение на VPN, подтвердите его в системном окне.',
  ]),
  AppReleaseNotes(versionName: '2.0.22', versionCode: 87, changes: [
    'Кнопка подключения подстраивается под высоту экрана. Состояние VPN и подписки закреплено внизу.',
    'В настройках справка находится в конце списка.',
  ]),
  AppReleaseNotes(versionName: '2.0.21', versionCode: 86, changes: [
    'При первом подключении Flow повторяет выбор адреса VPN, если за это время изменился маршрут в той же сети Wi-Fi.',
  ]),
  AppReleaseNotes(versionName: '2.0.20', versionCode: 85, changes: [
    'Почта Mail включена в рекомендации для прямого доступа при первой настройке.',
    'В настройках появились группы «Подключение» и «Личное» с пояснениями к каждому разделу.',
  ]),
  AppReleaseNotes(versionName: '2.0.19', versionCode: 84, changes: [
    'Кнопка «Открыть в Pushok Flow» в кабинете передаёт подписку прямо в приложение.',
    'Личную ссылку и QR-код можно добавить с главного экрана Flow.',
    'Вход в аккаунт по коду Pushok проходит внутри Flow. Код приходит в уведомлении бота.',
    'Удаление личного подключения очищает его старую привязку на телефоне.',
  ]),
  AppReleaseNotes(versionName: '2.0.18', versionCode: 83, changes: [
    'При сообщении о другом аккаунте или изменённой ссылке Shop на главной появляется кнопка безопасного восстановления подключения.',
    'Отвязка требует отдельного подтверждения и выключенного VPN. Она удаляет только местную привязку и не меняет оплаченные подписки или аккаунт.',
    'После успешной отвязки Flow один раз запрашивает личное подключение текущего аккаунта. Туннель самопроизвольно не включается.',
  ]),
  AppReleaseNotes(versionName: '2.0.17', versionCode: 82, changes: [
    'Обнаруженное изменение Wi-Fi, мобильной сети или доступных маршрутов отменяет устаревшие основания для автоматического перехода на резерв. Проверка повторяется после стабилизации сети.',
    'Отложенное решение о переходе действует ограниченное время и исполняется только один раз. Старые проверки не могут изменить новое подключение.',
    'Если переход не удался после остановки прежнего туннеля, Flow отдельно проверяет возможность его восстановления с учётом текущего аккаунта, подписки и системной защиты трафика.',
  ]),
  AppReleaseNotes(versionName: '2.0.16', versionCode: 81, changes: [
    'Временная недоступность сервиса проверки связи больше не вызывает автоматический переход на резервный сервер. Приложение показывает отдельное спокойное уведомление.',
    'Дополнительный IPv4/IPv6-адрес используется перед подключением только при свежем подтверждении магазина. Истечение подтверждения не прерывает работающий туннель.',
    'Обновление подтверждения сохраняет выбранный сервер. Перевод часов и повтор старого ответа не продлевают срок действия дополнительного адреса.',
  ]),
  AppReleaseNotes(versionName: '2.0.15', versionCode: 80, changes: [
    'Получение профиля больше не продолжает устаревшую команду подключения после остановки, смены аккаунта, профиля или возвращения в приложение.',
    'Проверка интернета повторно сверяет действующее подключение перед показом результата. Частые запросы не создают очередь проверок.',
    'Повтор получения подписки после ограничения Shop запускается по истечении паузы. Изменение времени телефона не удлиняет ожидание и не обходит ограничение.',
    'Чтение состояния подписок ограничено по времени. Недоступный ответ не удаляет сохранённые профили и не прерывает операции их обновления.',
  ]),
  AppReleaseNotes(versionName: '2.0.14', versionCode: 79, changes: [
    'Показатель «Отклик» измеряет TCP-подключение к контрольному сервису через действующее подключение Flow. Поиск адреса DNS не входит в число миллисекунд.',
    'Смена подключения, выход из приложения или нажатие «Отключить» отменяют устаревший замер. Если проверенный маршрут недоступен, отображается прочерк.',
    'В справке уточнён смысл показателей: отклик, трафик и возраст обмена ключами описывают разные свойства подключения.',
  ]),
  AppReleaseNotes(versionName: '2.0.13', versionCode: 78, changes: [
    'Добавлена поддержка дополнительного IPv4/IPv6-адреса узла после отдельной проверки в магазине. Действующие ссылки подключения сохраняются.',
    'Перед подключением Flow проверяет доступный локальный маршрут к адресам узла. Уже работающий туннель ради выбора адреса не перезапускается.',
    'Обновление формата личной подписки сохраняет выбранный профиль, аккаунт и настройки прямого доступа приложений.',
  ]),
  AppReleaseNotes(versionName: '2.0.12', versionCode: 77, changes: [
    'Проверка интернета учитывает доступные маршруты IPv4 и IPv6. Недоступное семейство адресов больше не мешает проверить рабочий путь через туннель.',
    'Результат проверки отменяется при смене подключения или нажатии «Отключить». Диагностика имеет ограниченное время ожидания.',
  ]),
  AppReleaseNotes(versionName: '2.0.11', versionCode: 76, changes: [
    'Перед подключением Flow обновляет управляемую подписку. При временной сетевой ошибке можно использовать сохранённый профиль, только пока доступ действует.',
    'Переход на заранее сохранённый резерв разрешён только при подтверждённой системной защите трафика. Если условия не выполнены, Flow сохраняет текущее подключение и предлагает ручной переход через раздел серверов.',
    'Кнопка «Отключить» отменяет ожидающее подключение, в том числе из виджета или после системного запроса разрешения Android.',
    'Настройки маршрутов сохраняются. Переключение проверяет текущий аккаунт и срок подписки; при действующей сессии повторный вход через Telegram не нужен.',
  ]),
  AppReleaseNotes(versionName: '2.0.10', versionCode: 75, changes: [
    'Режим «Сайты напрямую» включается отдельным переключателем и после обновления выключен. Список сайтов и настройки отдельных приложений сохранены. После изменения режима переподключите Flow.',
    'Главная показывает ожидание отклика, пока свежая статистика не зафиксировала успешный обмен с сервером. Устаревшие и недоступные данные не выдаются за отсутствие ответа.',
  ]),
  AppReleaseNotes(versionName: '2.0.9', versionCode: 74, changes: [
    'Газпромбанк добавлен в рекомендации для прямого подключения. В разделе «Маршруты» можно включить прямой доступ для Газпромбанка и 2ГИС.',
  ]),
  AppReleaseNotes(versionName: '2.0.8', versionCode: 73, changes: [
    'Проверка DNS и HTTPS через туннель с телефона и передача результата в личную поддержку.',
  ]),
  AppReleaseNotes(versionName: '2.0.7', versionCode: 72, changes: [
    'Время обновлений и сроки подписки отображаются по Москве (МСК).',
  ]),
  AppReleaseNotes(versionName: '2.0.6', versionCode: 71, changes: [
    'В маршрутах есть 15 рекомендованных приложений и выбор прямого подключения для 12 сайтов в браузере.',
    'Если Telegram не выходит на связь, на главной можно получить гостевое подключение на семь суток.',
    'Кнопка MTProxy открывает действующий прокси Pushok в Telegram. Подтвердите подключение после возврата в Flow.',
  ]),
  AppReleaseNotes(versionName: '2.0.5', versionCode: 70, changes: [
    'В настройках видны IP-адреса телефона и расход трафика по приложениям за 24 часа.',
    'Системный жест «Назад» возвращает из раздела в настройки, затем на главную.',
  ]),
  AppReleaseNotes(versionName: '2.0.4', versionCode: 69, changes: [
    'На плитке быстрых настроек Android теперь мордочка Пушка.',
  ]),
  AppReleaseNotes(versionName: '2.0.3', versionCode: 68, changes: [
    'Вход открывает Telegram на телефоне. Без Telegram кнопка подключения получает гостевой доступ на семь суток.',
  ]),
  AppReleaseNotes(versionName: '2.0.2', versionCode: 67, changes: [
    'Виджет показывает цветного Пушка при подключении и серого при отключении.',
    'На главной увеличена кнопка, усилено свечение волн и изменено расположение показателей и сообщений.',
  ]),
  AppReleaseNotes(versionName: '2.0.1', versionCode: 66, changes: [
    'Новая иконка Пушка, компактный виджет и подключение из шторки Android.',
    'Обновлена главная, добавлены замер задержки и подключение свайпом вверх.',
  ]),
  AppReleaseNotes(versionName: '2.0.0', versionCode: 65, changes: [
    'Личное подключение Flow. Вход через кабинет MTProxy в браузере.',
  ]),
  AppReleaseNotes(versionName: '0.64.0', versionCode: 64, changes: [
    'Теперь большая кнопка «Подключить» сама запускает вход через Telegram, проверку личной подписки Shop и подключение после её выдачи.',
    'При повторном входе в тот же подтверждённый аккаунт Flow проверяет сохранённую личную подписку без лишнего обмена одноразовыми ключами.',
    'Убраны отдельная кнопка входа и «Добавить сервер» с главной; продление подписки перенесено ниже статуса соединения.',
    'Повторные обращения к Shop ограничены после ответа 429; ручные профили доступны через настройки.',
  ]),
  AppReleaseNotes(versionName: '0.63.0', versionCode: 63, changes: [
    'Добавлен виджет домашнего экрана для подключения и отключения выбранного профиля.',
    'В шторке Android отображается состояние подключения с кнопкой отключения.',
    'В настройках аккаунта можно разрешить уведомления о балансе и кампаниях после подключения Firebase на сервере.',
  ]),
  AppReleaseNotes(versionName: '0.62.0', versionCode: 62, changes: [
    'Личная подписка Shop привязана к подтверждённому аккаунту Pushok, а не телефону: передаётся только одноразовый билет входа.',
    'На главной появились «Продлить» и «Удалить конфиг». Продление открывает Shop; удаление отключает автоимпорт, сохраняя аккаунт и доступ.',
    'Добавлены безопасные проверки удаления, повторного входа и сохранения остальных профилей.',
  ]),
  AppReleaseNotes(versionName: '0.61.0', versionCode: 61, changes: [
    'Исправлена диагностика подключения Shop: другой телефон, повторное подтверждение входа и конфликт аккаунта теперь различаются.',
    'Неизвестный ответ Shop больше не выдаётся за чужое устройство. Секретные коды подтверждения и ссылки остаются внутри Android.',
    'Получение личного профиля, маршруты и остальные настройки сохраняют прежнее поведение.',
  ]),
  AppReleaseNotes(versionName: '0.60.0', versionCode: 60, changes: [
    'Оставлена одна главная: кнопка подключения, вход через MTProxy, получение личного конфига, состояние подписки и туннеля.',
    'Маршруты, серверы, аккаунт, обновления и Pushok ИИ перенесены в настройки по шестерёнке; справка размещена первой.',
    'Главная показывает реальный трафик и возраст обмена ключами. Пинг не выдаётся за измеренный, если замер недоступен.',
  ]),
];

AppReleaseNotes? bundledAppRelease(String version, int build) {
  for (final release in bundledAppReleaseHistory) {
    if (release.matches(version, build)) return release;
  }
  return null;
}
