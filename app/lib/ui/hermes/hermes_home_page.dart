import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../pet/pet_theme.dart';
import '../../state/appearance_state.dart';
import '../pet/pet_home_page.dart';
import '../phone/phone_panel.dart';
import '../theme/theme.dart';
import 'hermes_chat_page.dart';

/// hermes-go 的主壳：R-01 宠物首页 + Hermes 对话 + 手机操控面板。
///
/// 底部是悬浮的玻璃 Dock。宠物页自带莱茵纸面背景（渐变 + 光晕 + 细网格 +
/// ∞ 水印），对话与手机面板两页铺上主题的 [AppBackdrop]。
class HermesHomePage extends ConsumerStatefulWidget {
  const HermesHomePage({super.key});

  @override
  ConsumerState<HermesHomePage> createState() => _HermesHomePageState();
}

class _HermesHomePageState extends ConsumerState<HermesHomePage> {
  int _index = 0;

  /// 宠物首页把任务交给对话页：写入非空字符串 → 对话页发出该消息。
  final ValueNotifier<String?> _promptRelay = ValueNotifier<String?>(null);

  /// 对话页把「思考 / 待机」写给宠物的环境态。
  final ValueNotifier<PetMood> _petAmbient = ValueNotifier<PetMood>(PetMood.idle);

  @override
  void dispose() {
    _promptRelay.dispose();
    _petAmbient.dispose();
    super.dispose();
  }

  void _openChat(String? prompt) {
    if (prompt != null && prompt.trim().isNotEmpty) _promptRelay.value = prompt;
    _selectTab(1);
  }

  void _selectTab(int index) {
    if (_index == index) return;
    setState(() => _index = index);
  }

  void _setPetAmbient(PetMood mood) {
    if (_petAmbient.value != mood) _petAmbient.value = mood;
  }

  @override
  Widget build(BuildContext context) {
    final accent = ref.watch(accentProvider);
    final disableAnimations = MediaQuery.disableAnimationsOf(context);
    return Scaffold(
      extendBody: true,
      backgroundColor: Colors.transparent,
      body: Stack(
        fit: StackFit.expand,
        children: [
          IndexedStack(
            index: _index,
            children: [
              PetHomePage(
                accentId: accent.id,
                reducedMotion: disableAnimations,
                ambientMood: _petAmbient,
                onAccentSelected: (id) => unawaited(ref.read(appearanceProvider.notifier).selectPreset(id)),
                onOpenChat: _openChat,
              ),
              _BackdropPage(
                child: HermesChatPage(
                  onFocus: () => _selectTab(1),
                  promptRelay: _promptRelay,
                  onPetMood: _setPetAmbient,
                ),
              ),
              const _BackdropPage(child: PhonePanel()),
            ],
          ),
          Positioned(
            left: 0,
            right: 0,
            bottom: 0,
            child: SafeArea(
              top: false,
              child: Padding(
                padding: const EdgeInsets.fromLTRB(18, 0, 18, 10),
                child: Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 420),
                    child: _GlassDock(index: _index, accentId: accent.id, onSelected: _selectTab),
                  ),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _BackdropPage extends StatelessWidget {
  const _BackdropPage({required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Stack(
      fit: StackFit.expand,
      children: [
        AppBackdrop(child: SizedBox.expand()),
        child,
      ],
    );
  }
}

/// 悬浮玻璃 Dock：R-01 / 对话 / 手机。
class _GlassDock extends StatelessWidget {
  const _GlassDock({required this.index, required this.accentId, required this.onSelected});

  final int index;
  final String accentId;
  final ValueChanged<int> onSelected;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final palette = PetPalette.resolve(context, accentId);
    return GlassSurface(
      tier: GlassTier.chrome,
      borderRadius: BorderRadius.circular(24),
      padding: const EdgeInsets.all(5),
      child: Row(
        children: [
          Expanded(
            child: _DockItem(
              label: 'R-01',
              selected: index == 0,
              onTap: () => onSelected(0),
              icon: _MiniPetTabIcon(palette: palette, active: index == 0),
            ),
          ),
          Expanded(
            child: _DockItem(
              label: '对话',
              selected: index == 1,
              onTap: () => onSelected(1),
              icon: Icon(
                index == 1 ? Icons.chat_bubble_rounded : Icons.chat_bubble_outline_rounded,
                size: 19,
                color: index == 1 ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
              ),
            ),
          ),
          Expanded(
            child: _DockItem(
              label: '手机',
              selected: index == 2,
              onTap: () => onSelected(2),
              icon: Icon(
                Icons.phone_android_rounded,
                size: 19,
                color: index == 2 ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _DockItem extends StatelessWidget {
  const _DockItem({required this.label, required this.selected, required this.onTap, required this.icon});

  final String label;
  final bool selected;
  final VoidCallback onTap;
  final Widget icon;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Semantics(
      button: true,
      selected: selected,
      label: label,
      child: Material(
        color: Colors.transparent,
        child: InkWell(
          borderRadius: BorderRadius.circular(19),
          onTap: onTap,
          child: AnimatedContainer(
            duration: AppMotion.standard,
            curve: AppMotion.std,
            height: 46,
            decoration: BoxDecoration(
              color: selected ? scheme.primaryContainer : Colors.transparent,
              borderRadius: BorderRadius.circular(19),
            ),
            child: Row(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                icon,
                const SizedBox(width: 7),
                Text(
                  label,
                  style: TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.w700,
                    letterSpacing: 0.2,
                    color: selected ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _MiniPetTabIcon extends StatelessWidget {
  const _MiniPetTabIcon({required this.palette, required this.active});

  final PetPalette palette;
  final bool active;

  @override
  Widget build(BuildContext context) {
    final eyeColor = active ? palette.eye : palette.eye;
    Widget eye() => Container(
      width: 3,
      height: 7,
      decoration: BoxDecoration(color: eyeColor, borderRadius: BorderRadius.circular(1.6)),
    );
    return Transform.rotate(
      angle: -0.12,
      child: Container(
        width: 20,
        height: 19,
        decoration: BoxDecoration(
          borderRadius: BorderRadius.circular(7),
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: active ? [palette.a, palette.b, palette.c] : [palette.b, palette.c],
            stops: const [0, 0.55, 1],
          ),
        ),
        child: Center(
          child: Padding(
            padding: const EdgeInsets.only(top: 2.5),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [eye(), const SizedBox(width: 3.5), eye()],
            ),
          ),
        ),
      ),
    );
  }
}
