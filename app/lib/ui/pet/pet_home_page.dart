import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../../pet/pet_controller.dart';
import '../../pet/pet_theme.dart';
import '../../pet/pet_view.dart';
import '../theme/theme.dart';

const _mono = TextStyle(
  fontFamily: AppType.monoFamily,
  fontFeatures: AppType.monoFeatures,
  fontWeight: FontWeight.w500,
  letterSpacing: 1.1,
  height: 1.2,
);

/// R-01「莱茵培养体」首页 —— hermes-go 的第一屏。
///
/// 版式对照 Hermes 的宠物主页：顶部圆形玻璃按钮 + 头像/名称，中央是会呼吸、
/// 会变形的凝胶宠物，下面是中文大标题、输入条、建议指令和「SPECIMEN CONTROL」
/// 控制条。所有动作都是本地的；不属于宠物小把戏的输入交给 [onOpenChat] 送进
/// Hermes 对话。
class PetHomePage extends StatefulWidget {
  const PetHomePage({
    super.key,
    required this.accentId,
    required this.onAccentSelected,
    required this.onOpenChat,
    this.ambientMood,
    this.reducedMotion = false,
  });

  final String accentId;
  final ValueChanged<String> onAccentSelected;

  /// 切到「对话」标签；非空 [prompt] 会直接作为用户消息发出。
  final void Function(String? prompt) onOpenChat;

  /// 由对话控制器写入的环境态（思考 / 待机）。
  final ValueListenable<PetMood>? ambientMood;
  final bool reducedMotion;

  @override
  State<PetHomePage> createState() => _PetHomePageState();
}

class _PetHomePageState extends State<PetHomePage> {
  late final PetController _pet;
  final TextEditingController _input = TextEditingController();
  final FocusNode _inputFocus = FocusNode();
  final math.Random _rng = math.Random();

  String _bubbleFull = '';
  String _bubbleText = '';
  bool _bubbleVisible = false;
  Timer? _typeTimer;
  Timer? _hideTimer;
  int _lastBubbleNonce = 0;

  static const _petLinesLight = [
    '在呢！要一起看看手机吗？',
    '嘿嘿——今天的气色：−13.1 LUFS。',
    '摸摸可以，别把我泡进培养基里。',
    '我的眼睛会一直跟着你，像刻度环盯着 ∞。',
    '双环结构看久了，会想在里面打个滚。',
  ];
  static const _petLinesDark = [
    '机密档案期间，请保持安静。',
    'C-023 的权限……我只给你看一点点。',
    '……别盯着我的眼睛看，会被记录的。',
  ];
  static const _pokeLines = ['唔——被戳到了！', '喂！我还在校准阶段呢。', '＞＜ 别戳啦……'];
  static const _landLines = ['着陆成功。', '呼——又被你拎起来了。', '下次记得轻拿轻放。'];

  @override
  void initState() {
    super.initState();
    _pet = PetController(reducedMotion: widget.reducedMotion);
    widget.ambientMood?.addListener(_onAmbient);
    _onAmbient();
    _inputFocus.addListener(_onInputFocus);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _pet.reducedMotion = widget.reducedMotion || MediaQuery.disableAnimationsOf(context);
  }

  @override
  void didUpdateWidget(PetHomePage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.ambientMood != widget.ambientMood) {
      oldWidget.ambientMood?.removeListener(_onAmbient);
      widget.ambientMood?.addListener(_onAmbient);
      _onAmbient();
    }
  }

  @override
  void dispose() {
    widget.ambientMood?.removeListener(_onAmbient);
    _inputFocus.removeListener(_onInputFocus);
    _typeTimer?.cancel();
    _hideTimer?.cancel();
    _pet.dispose();
    _input.dispose();
    _inputFocus.dispose();
    super.dispose();
  }

  void _onAmbient() {
    final m = widget.ambientMood?.value;
    _pet.setAmbient(m == PetMood.thinking ? PetMood.thinking : null);
  }

  void _onInputFocus() {
    _pet.inputFocus = _inputFocus.hasFocus;
  }

  // ── 气泡 ───────────────────────────────────────────────────────────
  void _hush() {
    _typeTimer?.cancel();
    _hideTimer?.cancel();
    if (_bubbleVisible && mounted) setState(() => _bubbleVisible = false);
  }

  void _say(String text, {Duration hold = const Duration(seconds: 4)}) {
    _typeTimer?.cancel();
    _hideTimer?.cancel();
    final nonce = ++_lastBubbleNonce;
    _bubbleFull = text;
    setState(() {
      _bubbleVisible = true;
      _bubbleText = _pet.reducedMotion ? text : '';
    });
    if (_pet.reducedMotion) {
      _scheduleHide(nonce, text, hold);
      return;
    }
    var i = 0;
    _typeTimer = Timer.periodic(const Duration(milliseconds: 24), (timer) {
      if (!mounted || nonce != _lastBubbleNonce) {
        timer.cancel();
        return;
      }
      i = math.min(text.length, i + 2);
      setState(() => _bubbleText = text.substring(0, i));
      if (i >= text.length) {
        timer.cancel();
        _scheduleHide(nonce, text, hold);
      }
    });
  }

  void _scheduleHide(int nonce, String text, Duration hold) {
    _hideTimer = Timer(hold + Duration(milliseconds: text.length * 13), () {
      if (!mounted || nonce != _lastBubbleNonce) return;
      setState(() => _bubbleVisible = false);
    });
  }

  // ── 互动反应 ────────────────────────────────────────────────────────
  void _onPet() {
    final dark = Theme.of(context).brightness == Brightness.dark;
    _say((dark ? _petLinesDark : _petLinesLight)[_rng.nextInt((dark ? _petLinesDark : _petLinesLight).length)],
        hold: const Duration(milliseconds: 2300));
  }

  void _onPoke() {
    _say(_pokeLines[_rng.nextInt(_pokeLines.length)], hold: const Duration(milliseconds: 1900));
  }

  void _onDragStart() {
    if (_rng.nextDouble() < 0.6) _hush();
  }

  void _onDragEnd() {
    if (_rng.nextDouble() < 0.45) {
      _say(_landLines[_rng.nextInt(_landLines.length)], hold: const Duration(milliseconds: 2100));
    }
  }

  // ── 输入与本地意图 ──────────────────────────────────────────────────
  void _submitPrompt([String? raw]) {
    final text = (raw ?? _input.text).trim();
    if (text.isEmpty) {
      _say('先跟我说点什么吧——比如「展示一下你的眼睛」或者「换个配色」。', hold: const Duration(milliseconds: 3200));
      _inputFocus.requestFocus();
      return;
    }
    _input.clear();
    _hush();
    _pet.inputFocus = false;
    if (_handleLocalIntent(text)) return;
    // 其余交给 Hermes 对话：切到「对话」标签并直接发出这条消息。
    _pet.flashMood(PetMood.happy, 1.2);
    widget.onOpenChat(text);
  }

  bool _handleLocalIntent(String q) {
    final s = q.toLowerCase();
    bool has(List<String> words) => words.any((w) => s.contains(w));

    if (has(const ['眼睛', '眨眼', '展示', '看看你', 'wink'])) {
      _pet.startEyeShow(kEyeShowSteps);
      _say('看好了——左、右、上、下，眨眼，还能变成 ∞ 标志里的 + 和 −。', hold: const Duration(seconds: 6));
      return true;
    }
    if (has(const ['∞', '无限', '加号', '减号', 'logo', '标志'])) {
      _pet.startEyeShow(kInfinityEyeSteps);
      _say('∞ 的左环是 +，右环是 −；把它们拆下来，就是我的两只眼睛。', hold: const Duration(seconds: 5));
      return true;
    }
    if (has(const ['配色', '颜色', '主题', '雾蓝', '莱茵橙', '莱茵', '松石', '黛青', '暮紫', '琥珀', '石墨', '换色', '换个色'])) {
      const map = {
        '雾蓝': 'mist',
        '莱茵橙': 'rhine',
        '莱茵': 'rhine',
        '松石': 'turquoise',
        '黛青': 'daiqing',
        '暮紫': 'dusk',
        '琥珀': 'amber',
        '石墨': 'graphite',
      };
      String? pick;
      for (final entry in map.entries) {
        if (q.contains(entry.key)) {
          pick = entry.value;
          break;
        }
      }
      if (pick == null) {
        final ids = AppAccent.presets.map((p) => p.id).toList();
        pick = ids[(ids.indexOf(widget.accentId) + 1) % ids.length];
      }
      const labels = {
        'mist': '雾蓝',
        'rhine': '莱茵橙',
        'turquoise': '松石',
        'daiqing': '黛青',
        'dusk': '暮紫',
        'amber': '琥珀',
        'graphite': '石墨',
      };
      widget.onAccentSelected(pick);
      _pet.flashMood(PetMood.happy, 1.2);
      _say('换好了——现在是「${labels[pick] ?? pick}」。凝胶也会跟着一起变色。');
      return true;
    }
    if (has(const ['你好', '嗨', 'hello', 'hi', '在吗', '哈喽'])) {
      _pet.flashMood(PetMood.happy, 1.5);
      _say('你好呀！我是 R-01。点左上角的对话按钮，或者直接告诉我你想做什么。');
      return true;
    }
    if (has(const ['你是谁', '名字', '介绍', '叫什么', '品种'])) {
      _pet.flashMood(PetMood.happy, 1.4);
      _say('我是 R-01，莱茵生命分析系统里唯一的培养体——也是这个 App 的宠物门面。说点什么，我就交给 Hermes 去办。');
      return true;
    }
    if (has(const ['能做什么', '帮助', '功能', 'help', '会什么', '怎么玩'])) {
      _pet.flashMood(PetMood.curious, 2.2);
      _say('我会盯着你的手指看，被摸、被戳、被拎起来，还会变成 ∞ 里的 + 和 −。随便说个任务——比如「查看当前工作区」——我会把你送进对话交给 Hermes。',
          hold: const Duration(seconds: 6));
      return true;
    }
    if (has(const ['晚安', '睡', '困', '休息', 'sleep'])) {
      _pet.setBaseMood(PetMood.sleepy);
      _say('晚安……Zzz。想叫醒我，点一下「待机」就好。');
      return true;
    }
    if (has(const ['醒', '起床', '早上好', '早安', '待机'])) {
      _pet.setBaseMood(PetMood.idle);
      _pet.flashMood(PetMood.happy, 1.3);
      _say('早！今天想做点什么？');
      return true;
    }
    if (has(const ['谢谢', '感谢', 'thanks', 'thank'])) {
      _pet.flashMood(PetMood.happy, 1.5);
      _say('不客气！摸摸我就好。');
      return true;
    }
    return false;
  }

  void _onMoodChip(PetMood mood) {
    _pet.setBaseMood(mood);
    const lines = {
      PetMood.idle: '回到待机。眼睛继续跟着你。',
      PetMood.happy: '嘿嘿，今天也要开开心心地翻手机！',
      PetMood.curious: '嗯？你发现了什么？',
      PetMood.thinking: '让我想想……',
      PetMood.sleepy: '呼……让我眯一会儿……',
      PetMood.alert: '！有情况？',
    };
    _say(lines[mood] ?? '', hold: const Duration(milliseconds: 2300));
  }

  void _onPokeChip() {
    _pet.poke();
    _onPoke();
  }

  // ── 配色与说明面板 ──────────────────────────────────────────────────
  Future<void> _showOptionsSheet() async {
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: Colors.transparent,
      elevation: 0,
      isScrollControlled: true,
      builder: (sheetContext) => _PetOptionsSheet(
        accentId: widget.accentId,
        onAccentSelected: widget.onAccentSelected,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final palette = PetPalette.resolve(context, widget.accentId);
    final scheme = Theme.of(context).colorScheme;
    final isDark = palette.isDark;
    final muted = scheme.onSurfaceVariant;

    return Stack(
      fit: StackFit.expand,
      children: [
        AppBackdrop(child: SizedBox.expand()),
        IgnorePointer(child: CustomPaint(painter: _RhineBackdropPainter(isDark: isDark, ink: scheme.onSurface))),
        SafeArea(
          bottom: false,
          child: LayoutBuilder(
            builder: (context, constraints) {
              final stageHeight = (constraints.maxHeight * 0.34).clamp(226.0, 304.0).toDouble();
              return SingleChildScrollView(
                physics: const ClampingScrollPhysics(),
                keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
                child: ConstrainedBox(
                  constraints: BoxConstraints(minHeight: constraints.maxHeight),
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(18, 6, 18, 86),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        _TopBar(
                          palette: palette,
                          onOpenChat: () => widget.onOpenChat(null),
                          onMore: _showOptionsSheet,
                        ),
                        SizedBox(
                          height: stageHeight,
                          child: _Stage(
                            pet: _pet,
                            palette: palette,
                            bubbleVisible: _bubbleVisible,
                            bubbleText: _bubbleText.isEmpty ? _bubbleFull : _bubbleText,
                            bubbleNonce: _lastBubbleNonce,
                            onPet: _onPet,
                            onPoke: _onPoke,
                            onDragStart: _onDragStart,
                            onDragEnd: _onDragEnd,
                          ),
                        ),
                        _HeroCopy(muted: muted, accent: palette.accent),
                        const SizedBox(height: 12),
                        _Composer(
                          controller: _input,
                          focusNode: _inputFocus,
                          onSubmit: _submitPrompt,
                          accentButton: true,
                        ),
                        const SizedBox(height: 9),
                        _SuggestionChips(onPick: (text) => _submitPrompt(text)),
                        const SizedBox(height: 10),
                        _Console(
                          activeMood: _pet.baseMood,
                          onMood: _onMoodChip,
                          onPoke: _onPokeChip,
                        ),
                      ],
                    ),
                  ),
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Top bar
// ═══════════════════════════════════════════════════════════════════════
class _TopBar extends StatelessWidget {
  const _TopBar({required this.palette, required this.onOpenChat, required this.onMore});

  final PetPalette palette;
  final VoidCallback onOpenChat;
  final VoidCallback onMore;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Row(
      children: [
        _RoundGlassButton(icon: Icons.chat_bubble_outline_rounded, tooltip: '打开对话', onTap: onOpenChat),
        const SizedBox(width: 10),
        _MiniAvatar(palette: palette),
        const SizedBox(width: 10),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                'R-01',
                maxLines: 1,
                style: AppType.wordmark(size: 22, color: scheme.onSurface).copyWith(height: 1.02, letterSpacing: 0.2),
              ),
              const SizedBox(height: 3),
              Text(
                '莱茵培养体 · SPECIMEN PET AGENT',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: _mono.copyWith(fontSize: 8.5, color: scheme.onSurfaceVariant),
              ),
            ],
          ),
        ),
        const SizedBox(width: 8),
        _RoundGlassButton(icon: Icons.more_horiz_rounded, tooltip: '配色与说明', onTap: onMore),
      ],
    );
  }
}

class _RoundGlassButton extends StatelessWidget {
  const _RoundGlassButton({required this.icon, required this.tooltip, required this.onTap});

  final IconData icon;
  final String tooltip;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: Semantics(
        button: true,
        label: tooltip,
        child: GlassSurface(
          tier: GlassTier.pill,
          circle: true,
          onTap: onTap,
          child: SizedBox(
            width: 44,
            height: 44,
            child: Icon(icon, size: 21, color: scheme.onSurfaceVariant),
          ),
        ),
      ),
    );
  }
}

class _MiniAvatar extends StatelessWidget {
  const _MiniAvatar({required this.palette});

  final PetPalette palette;

  @override
  Widget build(BuildContext context) {
    Widget eye() => Container(
      width: 6,
      height: 15,
      decoration: BoxDecoration(color: palette.eye, borderRadius: BorderRadius.circular(3)),
    );
    return Transform.rotate(
      angle: -0.1,
      child: Container(
        width: 42,
        height: 42,
        decoration: BoxDecoration(
          borderRadius: BorderRadius.circular(13),
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [palette.a, palette.b, palette.c],
            stops: const [0, 0.55, 1],
          ),
          boxShadow: [
            BoxShadow(color: palette.shadow.withValues(alpha: palette.isDark ? 0.4 : 0.28), blurRadius: 12, offset: const Offset(0, 5)),
          ],
        ),
        child: Center(
          child: Padding(
            padding: const EdgeInsets.only(top: 5),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [eye(), const SizedBox(width: 6), eye()],
            ),
          ),
        ),
      ),
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Stage: pet + corner readouts + speech bubble
// ═══════════════════════════════════════════════════════════════════════
class _Stage extends StatelessWidget {
  const _Stage({
    required this.pet,
    required this.palette,
    required this.bubbleVisible,
    required this.bubbleText,
    required this.bubbleNonce,
    required this.onPet,
    required this.onPoke,
    required this.onDragStart,
    required this.onDragEnd,
  });

  final PetController pet;
  final PetPalette palette;
  final bool bubbleVisible;
  final String bubbleText;
  final int bubbleNonce;
  final VoidCallback onPet;
  final VoidCallback onPoke;
  final VoidCallback onDragStart;
  final VoidCallback onDragEnd;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final metaStyle = _mono.copyWith(fontSize: 8.2, color: scheme.onSurfaceVariant);
    return Stack(
      clipBehavior: Clip.none,
      children: [
        Positioned.fill(
          child: PetView(
            controller: pet,
            palette: palette,
            onPet: onPet,
            onPoke: onPoke,
            onDragStart: onDragStart,
            onDragEnd: onDragEnd,
          ),
        ),
        Positioned(
          left: 2,
          top: 2,
          child: IgnorePointer(child: Text('SPECIMEN R-01  ·  ∞ / LAB', style: metaStyle)),
        ),
        Positioned(
          right: 2,
          top: 2,
          child: IgnorePointer(
            child: Text(
              palette.isDark ? 'CLASSIFIED · C-023' : 'PUBLIC FEED',
              style: metaStyle.copyWith(color: scheme.onSurface, fontWeight: FontWeight.w700),
            ),
          ),
        ),
        Positioned(
          left: 2,
          bottom: 2,
          child: IgnorePointer(
            child: ValueListenableBuilder<PetReadout>(
              valueListenable: pet.readout,
              builder: (context, r, _) => Text('${r.state}  ·  ${r.eyes}', style: metaStyle),
            ),
          ),
        ),
        Positioned(
          right: 2,
          bottom: 2,
          child: IgnorePointer(
            child: ValueListenableBuilder<PetReadout>(
              valueListenable: pet.readout,
              builder: (context, r, _) => Text(r.coords, style: metaStyle),
            ),
          ),
        ),
        // speech bubble
        Positioned(
          left: 6,
          right: 6,
          top: 0,
          child: Center(
            child: IgnorePointer(
              ignoring: !bubbleVisible,
              child: AnimatedSlide(
                duration: const Duration(milliseconds: 240),
                curve: Curves.easeOutCubic,
                offset: bubbleVisible ? Offset.zero : const Offset(0, 0.12),
                child: AnimatedOpacity(
                  duration: const Duration(milliseconds: 200),
                  opacity: bubbleVisible ? 1 : 0,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 296),
                    child: GlassSurface(
                      tier: GlassTier.card,
                      borderRadius: BorderRadius.circular(18),
                      padding: const EdgeInsets.fromLTRB(15, 11, 15, 12),
                      child: Text(
                        bubbleText,
                        key: ValueKey<int>(bubbleNonce),
                        textAlign: TextAlign.center,
                        style: TextStyle(fontSize: 13, height: 1.5, fontWeight: FontWeight.w500, color: scheme.onSurface),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Headline
// ═══════════════════════════════════════════════════════════════════════
class _HeroCopy extends StatelessWidget {
  const _HeroCopy({required this.muted, required this.accent});

  final Color muted;
  final Color accent;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        Text(
          'R-01 · SPECIMEN PET AGENT — 莱茵培养体',
          textAlign: TextAlign.center,
          style: _mono.copyWith(fontSize: 9, letterSpacing: 1.4, color: muted),
        ),
        const SizedBox(height: 9),
        Text(
          '今天想一起研究什么？',
          textAlign: TextAlign.center,
          style: TextStyle(
            fontSize: 30,
            fontWeight: FontWeight.w800,
            letterSpacing: -0.6,
            height: 1.18,
            color: scheme.onSurface,
          ),
        ),
        const SizedBox(height: 8),
        Text(
          '问我一个问题，丢给我一个想法，或者让我带你在手机里逛逛。',
          textAlign: TextAlign.center,
          style: TextStyle(fontSize: 13.5, height: 1.55, color: muted),
        ),
      ],
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Composer
// ═══════════════════════════════════════════════════════════════════════
class _Composer extends StatelessWidget {
  const _Composer({
    required this.controller,
    required this.focusNode,
    required this.onSubmit,
    required this.accentButton,
  });

  final TextEditingController controller;
  final FocusNode focusNode;
  final ValueChanged<String> onSubmit;
  final bool accentButton;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(21),
      padding: const EdgeInsets.fromLTRB(18, 4, 6, 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          Expanded(
            child: TextField(
              controller: controller,
              focusNode: focusNode,
              minLines: 1,
              maxLines: 2,
              textInputAction: TextInputAction.send,
              onSubmitted: onSubmit,
              style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w500, color: scheme.onSurface),
              decoration: InputDecoration(
                hintText: '和 R-01 说点什么……',
                hintStyle: TextStyle(fontSize: 14.5, color: scheme.onSurfaceVariant.withValues(alpha: 0.86)),
                filled: false,
                isDense: true,
                border: InputBorder.none,
                enabledBorder: InputBorder.none,
                focusedBorder: InputBorder.none,
                contentPadding: const EdgeInsets.symmetric(vertical: 11),
              ),
            ),
          ),
          const SizedBox(width: 6),
          Semantics(
            button: true,
            label: '发送',
            child: Material(
              color: scheme.primary,
              borderRadius: BorderRadius.circular(15),
              elevation: 0,
              child: InkWell(
                borderRadius: BorderRadius.circular(15),
                onTap: () => onSubmit(controller.text),
                child: SizedBox(
                  width: 42,
                  height: 42,
                  child: Icon(Icons.arrow_upward_rounded, size: 21, color: scheme.onPrimary),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Suggestion chips
// ═══════════════════════════════════════════════════════════════════════
class _SuggestionChips extends StatelessWidget {
  const _SuggestionChips({required this.onPick});

  final ValueChanged<String> onPick;

  static const _chips = [
    ('展示一下你的眼睛', false),
    ('换个配色', false),
    ('查看当前工作区', true),
    ('你能做什么？', false),
  ];

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Wrap(
      alignment: WrapAlignment.center,
      spacing: 7,
      runSpacing: 7,
      children: [
        for (final (label, task) in _chips)
          GlassSurface(
            tier: GlassTier.pill,
            stadium: true,
            onTap: () => onPick(label),
            padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 8),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (task) ...[
                  Icon(Icons.arrow_outward_rounded, size: 12, color: scheme.primary),
                  const SizedBox(width: 4),
                ],
                Text(
                  label,
                  style: TextStyle(fontSize: 12, fontWeight: FontWeight.w500, color: scheme.onSurfaceVariant, height: 1.15),
                ),
              ],
            ),
          ),
      ],
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Specimen control console
// ═══════════════════════════════════════════════════════════════════════
class _Console extends StatelessWidget {
  const _Console({required this.activeMood, required this.onMood, required this.onPoke});

  final PetMood activeMood;
  final ValueChanged<PetMood> onMood;
  final VoidCallback onPoke;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return GlassSurface(
      tier: GlassTier.card,
      borderRadius: BorderRadius.circular(19),
      padding: const EdgeInsets.fromLTRB(12, 9, 12, 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Text('SPECIMEN CONTROL', style: _mono.copyWith(fontSize: 8.4, color: scheme.onSurfaceVariant)),
              const Spacer(),
              Flexible(
                child: Text(
                  '点按 · 摸摸  ·  双击 · 戳  ·  拖动 · 带走',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  textAlign: TextAlign.right,
                  style: _mono.copyWith(fontSize: 8, letterSpacing: 0.6, color: scheme.onSurfaceVariant.withValues(alpha: 0.9)),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 5,
            runSpacing: 5,
            children: [
              for (final m in PetMood.values)
                _ConsoleChip(label: m.zh, selected: m == activeMood, onTap: () => onMood(m)),
              _ConsoleChip(label: '戳一下', selected: false, onTap: onPoke),
            ],
          ),
        ],
      ),
    );
  }
}

class _ConsoleChip extends StatelessWidget {
  const _ConsoleChip({required this.label, required this.selected, required this.onTap});

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Semantics(
      button: true,
      selected: selected,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: AnimatedContainer(
          duration: AppMotion.quick,
          curve: AppMotion.std,
          height: 29,
          padding: const EdgeInsets.symmetric(horizontal: 10),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: selected ? scheme.primaryContainer : scheme.surface.withValues(alpha: 0.01),
            borderRadius: BorderRadius.circular(9),
            border: Border.all(
              color: selected ? Colors.transparent : scheme.outlineVariant,
              width: 1,
            ),
          ),
          child: Text(
            label,
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              height: 1.1,
              color: selected ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
            ),
          ),
        ),
      ),
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Options sheet: accent presets + about
// ═══════════════════════════════════════════════════════════════════════
class _PetOptionsSheet extends StatelessWidget {
  const _PetOptionsSheet({required this.accentId, required this.onAccentSelected});

  final String accentId;
  final ValueChanged<String> onAccentSelected;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final brightness = Theme.of(context).brightness;
    return SafeArea(
      top: false,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(12, 0, 12, 12),
        child: GlassSurface(
          tier: GlassTier.sheet,
          borderRadius: BorderRadius.circular(26),
          padding: const EdgeInsets.fromLTRB(20, 12, 20, 18),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Center(
                child: Container(
                  width: 36,
                  height: 4,
                  decoration: BoxDecoration(color: scheme.onSurfaceVariant.withValues(alpha: 0.35), borderRadius: BorderRadius.circular(2)),
                ),
              ),
              const SizedBox(height: 14),
              Text('R-01 · 控制台', style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: scheme.onSurface)),
              const SizedBox(height: 12),
              Text('配色 / ACCENT', style: _mono.copyWith(fontSize: 8.6, color: scheme.onSurfaceVariant)),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final preset in AppAccent.presets)
                    _AccentOption(
                      preset: preset,
                      brightness: brightness,
                      selected: preset.id == accentId,
                      onTap: () => onAccentSelected(preset.id),
                    ),
                ],
              ),
              const SizedBox(height: 14),
              Text('玩法 / HOW TO PLAY', style: _mono.copyWith(fontSize: 8.6, color: scheme.onSurfaceVariant)),
              const SizedBox(height: 6),
              Text(
                '移动手指或鼠标：眼睛跟着你；点按：摸摸；双击：戳一下；按住拖动：把它拎起来。\n说「展示一下你的眼睛」「换个配色」它会照做；说「查看当前工作区」之类的任务，它会把你送进对话交给 Hermes。',
                style: TextStyle(fontSize: 12.5, height: 1.65, color: scheme.onSurfaceVariant),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _AccentOption extends StatelessWidget {
  const _AccentOption({required this.preset, required this.brightness, required this.selected, required this.onTap});

  final AppAccent preset;
  final Brightness brightness;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Semantics(
      button: true,
      selected: selected,
      label: preset.label,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: AnimatedContainer(
          duration: AppMotion.quick,
          curve: AppMotion.std,
          padding: const EdgeInsets.fromLTRB(7, 5, 11, 5),
          decoration: BoxDecoration(
            color: selected ? scheme.primaryContainer : scheme.surface.withValues(alpha: 0.01),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(color: selected ? Colors.transparent : scheme.outlineVariant),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 16,
                height: 16,
                decoration: BoxDecoration(color: preset.seedFor(brightness), shape: BoxShape.circle),
              ),
              const SizedBox(width: 7),
              Text(
                preset.label,
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.w600,
                  color: selected ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

// ═══════════════════════════════════════════════════════════════════════
// Rhine Lab backdrop: fine grid + giant ∞ watermark
// ═══════════════════════════════════════════════════════════════════════
class _RhineBackdropPainter extends CustomPainter {
  const _RhineBackdropPainter({required this.isDark, required this.ink});

  final bool isDark;
  final Color ink;

  @override
  void paint(Canvas canvas, Size size) {
    // 细网格：只在画面上半部隐约可见
    final grid = Paint()
      ..color = ink.withValues(alpha: isDark ? 0.032 : 0.036)
      ..strokeWidth = 1;
    const step = 64.0;
    final fade = Rect.fromLTWH(0, 0, size.width, size.height * 0.82);
    canvas.save();
    canvas.clipRect(fade);
    for (var x = step; x < size.width; x += step) {
      canvas.drawLine(Offset(x, 0), Offset(x, fade.height), grid);
    }
    for (var y = step; y < fade.height; y += step) {
      canvas.drawLine(Offset(0, y), Offset(size.width, y), grid);
    }
    canvas.restore();

    // 巨大的 ∞ 水印（右侧略出画）
    canvas.save();
    final scale = size.width * 0.92 / 240;
    canvas.translate(size.width * 0.86, size.height * 0.19);
    canvas.rotate(-9 * math.pi / 180);
    canvas.scale(scale);
    _paintInfinity(canvas, ink.withValues(alpha: isDark ? 0.04 : 0.038));
    canvas.restore();
  }

  void _paintInfinity(Canvas canvas, Color color) {
    final stroke = Paint()
      ..color = color
      ..style = PaintingStyle.stroke
      ..strokeWidth = 22;
    canvas.drawCircle(const Offset(60, 62), 42, stroke);
    canvas.drawCircle(const Offset(180, 62), 42, stroke);
    canvas.drawLine(const Offset(89.7, 32.3), const Offset(150.3, 91.7), stroke);
    canvas.drawLine(const Offset(150.3, 32.3), const Offset(89.7, 91.7), stroke);
    final fill = Paint()..color = color;
    canvas.drawRect(const Rect.fromLTWH(48, 59, 24, 6), fill);
    canvas.drawRect(const Rect.fromLTWH(57, 50, 6, 24), fill);
    canvas.drawRect(const Rect.fromLTWH(168, 59, 24, 6), fill);
  }

  @override
  bool shouldRepaint(_RhineBackdropPainter oldDelegate) => oldDelegate.isDark != isDark || oldDelegate.ink != ink;
}
