import 'package:flutter/material.dart';

import '../phone/phone_panel.dart';
import 'hermes_chat_page.dart';

/// Primary Hermes Go surface: local Hermes chat plus the existing phone
/// control panel.
class HermesHomePage extends StatefulWidget {
  const HermesHomePage({super.key});

  @override
  State<HermesHomePage> createState() => _HermesHomePageState();
}

class _HermesHomePageState extends State<HermesHomePage> {
  int _index = 0;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: IndexedStack(
        index: _index,
        children: [
          HermesChatPage(onFocus: () => setState(() => _index = 0)),
          const PhonePanel(),
        ],
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _index,
        onDestinationSelected: (index) => setState(() => _index = index),
        destinations: const [
          NavigationDestination(
            icon: Icon(Icons.auto_awesome_outlined),
            selectedIcon: Icon(Icons.auto_awesome),
            label: '对话',
          ),
          NavigationDestination(
            icon: Icon(Icons.phone_android_outlined),
            selectedIcon: Icon(Icons.phone_android),
            label: '手机',
          ),
        ],
      ),
    );
  }
}
