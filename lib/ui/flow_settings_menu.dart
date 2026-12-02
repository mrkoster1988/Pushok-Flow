import 'package:material_ui/material_ui.dart';

import '../design/pushok_theme.dart';

/// One visible Home and an intentionally flat Settings directory.
class FlowSettingsMenu extends StatelessWidget {
  const FlowSettingsMenu({super.key, required this.onSelect});

  final ValueChanged<int> onSelect;

  Widget _entry(String keyName, String title, String caption, IconData icon,
      int section) => ListTile(
    key: ValueKey(keyName),
    contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 3),
    leading: Icon(icon, color: PushokPalette.glowCyan),
    title: Text(title, style: const TextStyle(fontWeight: FontWeight.w700)),
    subtitle: Text(caption, style: const TextStyle(color: PushokPalette.muted)),
    trailing: const Icon(Icons.chevron_right, color: PushokPalette.muted),
    onTap: () => onSelect(section),
  );

  Widget _group(String title, List<Widget> entries) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      Padding(
        padding: const EdgeInsets.fromLTRB(5, 16, 5, 6),
        child: Semantics(header: true, child: Text(title,
          style: const TextStyle(color: PushokPalette.teal, fontWeight: FontWeight.w700))),
      ),
      PushokPanel(padding: EdgeInsets.zero, child: Column(children: [
        for (var i = 0; i < entries.length; i++) ...[
          if (i > 0) const Divider(height: 1, indent: 54, endIndent: 14),
          entries[i],
        ],
      ])),
    ],
  );

  @override
  Widget build(BuildContext context) => ListView(
    key: const Key('flow_settings_menu'),
    children: [
      PushokPanel(padding: EdgeInsets.zero, child:
        _entry('settings_help', 'Справка', 'Первое подключение и диагностика',
          Icons.help_outline, 5)),
      _group('Подключение', [
        _entry('settings_servers', 'Серверы и подписки', 'Выбор сервера, импорт ссылки или QR-кода', Icons.dns_outlined, 2),
        _entry('settings_routes', 'Маршруты', 'Приложения с прямым доступом', Icons.alt_route_outlined, 1),
        _entry('settings_sites', 'Сайты напрямую', 'Исключения для браузера', Icons.language, 8),
        _entry('settings_traffic', 'IP и трафик', 'Адреса телефона и расход трафика', Icons.bar_chart, 7),
      ]),
      _group('Личное', [
        _entry('settings_profile', 'Аккаунт и обновления', 'Профиль, баланс и версия Flow', Icons.person_outline, 4),
        _entry('settings_assistant', 'Pushok ИИ', 'Задать вопрос или предложить идею', Icons.auto_awesome_outlined, 3),
      ]),
    ],
  );
}

/// Help comes first in Settings. Do not claim an RTT when only a WireGuard
/// handshake timestamp is available in the native diagnostics.
class FlowHelpPage extends StatelessWidget {
  const FlowHelpPage({super.key, this.onDiagnostics});
  final VoidCallback? onDiagnostics;

  @override
  Widget build(BuildContext context) => ListView(
    key: const Key('flow_help_screen'),
    children: [
      PushokPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text('Как подключиться',
            style: TextStyle(fontSize: 19, fontWeight: FontWeight.w800)),
          const SizedBox(height: 12),
          const Text('1. На главной нажмите «Подключить». '
            'Подтвердите код в MTProxy.'),
          const SizedBox(height: 8),
          const Text('2. Нажмите «Получить конфиг». '
            'Shop выдаст личное подключение, когда оно будет готово.'),
          const SizedBox(height: 8),
          const Text('3. Нажмите «Подключить» и подтвердите '
            'системное разрешение Android.'),
          const SizedBox(height: 12),
          const Text('Ручные профили, QR и подписки перенесены в '
            '«Настройки → Серверы и подписки», прямой трафик — в «Маршруты».',
            style: TextStyle(color: PushokPalette.muted)),
        ],
      )),
      const SizedBox(height: 11),
      PushokPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text('Показатели и диагностика',
            style: TextStyle(fontSize: 17, fontWeight: FontWeight.w800)),
          const SizedBox(height: 9),
          const Text('Отклик — время TCP-подключения к pushok.shop через Flow, '
            'без времени поиска адреса DNS. Это не замер скорости загрузки. '
            'Прочерк означает, что актуального замера нет. Возраст последнего '
            'обмена ключами показан отдельно. Срок доступа относится '
            'только к выбранному профилю.',
            style: TextStyle(color: PushokPalette.muted)),
          const SizedBox(height: 12),
          OutlinedButton.icon(
            key: const Key('open_diagnostics_from_help'),
            onPressed: onDiagnostics,
            icon: const Icon(Icons.info_outline),
            label: const Text('Открыть диагностику'),
          ),
        ],
      )),
    ],
  );
}
