// 顶栏 63×63 与轮次 60×60 小宠物：情绪 key、工具徽标分类、完成动画与中断、
// 失败不庆祝、显式 celebrate 控制、经中性姿态的快速切换、旧工具相位、agents 合体与重新挂载。

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/mini_pet_avatar.dart';
import 'package:hermes_go/pet/pet_painter.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/pet/pet_tool_morph.dart';
import 'package:hermes_go/pet/pet_tool_shapes.dart';

Widget _host(
  PetMood mood, {
  String? toolName,
  int toolSeed = 0,
  bool? celebrate,
  bool reduced = false,
  bool tickerEnabled = true,
}) {
  return MaterialApp(
    home: MediaQuery(
      data: MediaQueryData(disableAnimations: reduced),
      child: TickerMode(
        enabled: tickerEnabled,
        child: Scaffold(
          body: Center(
            child: MiniPetAvatar(mood: mood, toolName: toolName, toolSeed: toolSeed, celebrate: celebrate),
          ),
        ),
      ),
    ),
  );
}

Widget _turnHost(
  PetMood mood, {
  String? toolName,
  int toolSeed = 0,
  bool celebrate = false,
  bool reduced = false,
  bool tickerEnabled = true,
}) {
  return MaterialApp(
    home: MediaQuery(
      data: MediaQueryData(disableAnimations: reduced),
      child: TickerMode(
        enabled: tickerEnabled,
        child: Scaffold(
          body: Center(
            child: TurnPetAvatar(mood: mood, toolName: toolName, toolSeed: toolSeed, celebrate: celebrate),
          ),
        ),
      ),
    ),
  );
}

Finder _key(String name) => find.byKey(ValueKey('hermes-mini-pet-$name'));

Finder _turnKey(String name) => find.byKey(ValueKey('hermes-turn-pet-$name'));

MiniPetPainter _painterFor(WidgetTester tester, Finder avatar) {
  final paint = tester.widget<CustomPaint>(find.descendant(of: avatar, matching: find.byType(CustomPaint)));
  return paint.painter! as MiniPetPainter;
}

MiniPetPainter _painter(WidgetTester tester) => _painterFor(tester, find.byType(MiniPetAvatar));

MiniPetPainter _turnPainter(WidgetTester tester) => _painterFor(tester, find.byType(TurnPetAvatar));

int _seedStartingWith(PetToolShapeKind kind) {
  for (var seed = 0; seed < 256; seed++) {
    final frame = resolveToolMorphFrame(0, toolSeed: seed);
    if (frame.fromKind == kind && frame.toKind == kind) return seed;
  }
  throw StateError('no seed starts with $kind');
}

PetActor _avatarActor(WidgetTester tester, bool turn) =>
    (turn ? _turnPainter(tester) : _painter(tester)).pose.actors.single;

void main() {
  test('tool names map to compact visual families', () {
    expect(miniPetToolKindFor(null), MiniPetToolKind.generic);
    expect(miniPetToolKindFor('mcp__phone__tap'), MiniPetToolKind.phone);
    expect(miniPetToolKindFor('web_search'), MiniPetToolKind.search);
    expect(miniPetToolKindFor('browser_navigate'), MiniPetToolKind.search);
    expect(miniPetToolKindFor('terminal'), MiniPetToolKind.terminal);
    expect(miniPetToolKindFor('execute_code'), MiniPetToolKind.terminal);
    expect(miniPetToolKindFor('read_file'), MiniPetToolKind.generic);
  });

  testWidgets('renders 63x63 with mood key and tool badge kind', (tester) async {
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('idle'), findsOneWidget);
    expect(tester.getSize(find.byType(MiniPetAvatar)), const Size(63, 63));
    expect(_painter(tester).showToolBadge, isFalse);

    await tester.pumpWidget(_host(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    expect(_key('tool'), findsOneWidget);
    expect(_painter(tester).showToolBadge, isTrue);
    expect(_painter(tester).toolKind, MiniPetToolKind.terminal);

    // 同一工具状态切换工具名：徽标类别立即切换。
    await tester.pumpWidget(_host(PetMood.tool, toolName: 'web_search'));
    await tester.pump();
    expect(_key('tool'), findsOneWidget);
    expect(_painter(tester).toolKind, MiniPetToolKind.search);
    expect(_painter(tester).showToolBadge, isTrue);

    // 思考 / 好奇 / 加载 / 说话都有各自 key。
    for (final mood in <PetMood>[
      PetMood.thinking,
      PetMood.curious,
      PetMood.loading,
      PetMood.speaking,
      PetMood.listening,
      PetMood.happy,
      PetMood.wake,
      PetMood.goodbye,
    ]) {
      await tester.pumpWidget(_host(mood));
      await tester.pump();
      expect(find.byKey(ValueKey('hermes-mini-pet-${mood.name}')), findsOneWidget);
    }
  });

  testWidgets('TurnPetAvatar is a sibling with 60x60 size, turn keys, and no badges', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(find.byType(MiniPetAvatar), findsNothing);
    expect(tester.getSize(find.byType(TurnPetAvatar)), const Size(60, 60));
    expect(_turnPainter(tester).showToolBadge, isFalse);
    expect(_turnPainter(tester).failedBadge, isFalse);

    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    expect(_turnKey('tool'), findsOneWidget);
    expect(_turnPainter(tester).showToolBadge, isFalse);
    expect(_turnPainter(tester).failedBadge, isFalse);
    expect(_turnPainter(tester).toolKind, MiniPetToolKind.terminal);

    await tester.pumpWidget(_turnHost(PetMood.alert, toolName: 'web_search'));
    await tester.pump();
    expect(_turnKey('alert'), findsOneWidget);
    expect(_turnPainter(tester).failedBadge, isFalse);
    expect(_turnPainter(tester).showToolBadge, isFalse);

    for (final mood in <PetMood>[
      PetMood.thinking,
      PetMood.loading,
      PetMood.speaking,
      PetMood.listening,
      PetMood.happy,
      PetMood.agents,
    ]) {
      await tester.pumpWidget(_turnHost(mood));
      await tester.pump();
      expect(find.byKey(ValueKey('hermes-turn-pet-${mood.name}')), findsOneWidget);
    }

    // 两个组件同时出现时按具体类型区分，顶栏保留 63×63 与徽标能力。
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Row(
            children: [
              MiniPetAvatar(mood: PetMood.tool, toolName: 'terminal'),
              TurnPetAvatar(mood: PetMood.tool, toolName: 'terminal', celebrate: false),
            ],
          ),
        ),
      ),
    );
    await tester.pump();
    expect(find.byType(MiniPetAvatar), findsOneWidget);
    expect(find.byType(TurnPetAvatar), findsOneWidget);
    expect(tester.getSize(find.byType(MiniPetAvatar)), const Size(63, 63));
    expect(tester.getSize(find.byType(TurnPetAvatar)), const Size(60, 60));
    expect(_painter(tester).showToolBadge, isTrue);
    expect(_turnPainter(tester).showToolBadge, isFalse);
  });

  testWidgets('busy to idle automatically plays completed then returns to idle', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    expect(_key('thinking'), findsOneWidget);

    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);

    await tester.pump(const Duration(milliseconds: 120));
    expect(_key('completed'), findsOneWidget);
    expect(_painter(tester).pose.actors.single.center.dy, lessThan(160));
    await tester.pump(const Duration(milliseconds: 760));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('tool to idle also triggers completed', (tester) async {
    await tester.pumpWidget(_host(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 1000));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('explicit celebrate controls completion and later false does not cancel it', (tester) async {
    // 默认 false：忙转闲不自动庆祝。
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    await tester.pump(const Duration(milliseconds: 200));
    expect(_turnKey('idle'), findsOneWidget);

    // 显式 true：本次转为 idle 播放一次完成轻跳。
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_turnKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 120));
    expect(_turnKey('completed'), findsOneWidget);

    // 后续重建改传 false 不取消已经开始轻跳。
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: false));
    await tester.pump();
    expect(_turnKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 700));
    expect(_turnKey('idle'), findsOneWidget);

    // 显式 true 也适用于非忙状态（由外层判断成功）。
    await tester.pumpWidget(_turnHost(PetMood.alert, toolName: 'terminal'));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_turnKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 800));
    expect(_turnKey('idle'), findsOneWidget);
  });

  testWidgets('MiniPetAvatar explicit false suppresses auto completion while true works from alert', (tester) async {
    await tester.pumpWidget(_host(PetMood.tool, toolName: 'terminal', celebrate: false));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pumpWidget(_host(PetMood.idle, celebrate: false));
    await tester.pump();
    expect(_key('idle'), findsOneWidget);
    expect(_key('completed'), findsNothing);
    await tester.pump(const Duration(milliseconds: 200));
    expect(_key('idle'), findsOneWidget);

    await tester.pumpWidget(_host(PetMood.alert, toolName: 'web_search', celebrate: false));
    await tester.pump();
    await tester.pumpWidget(_host(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    // 后续重建传 false 不打断已开始的轻跳。
    await tester.pumpWidget(_host(PetMood.idle, celebrate: false));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 780));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('tool exit retracts shape to neutral circle over about 150ms, eyes stay horizontal', (tester) async {
    final seed = _seedStartingWith(PetToolShapeKind.square);
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed));
    await tester.pump();
    double eyeY() => _turnPainter(tester).pose.actors.single.eyes.first.center.dy;
    expect(eyeY(), closeTo(156.5, 0.01));
    final before = _turnPainter(tester).pose.actors.single.bodyPath!.getBounds();
    expect(before.width, greaterThan(1));

    await tester.pumpWidget(_turnHost(PetMood.idle, toolSeed: seed));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    expect(eyeY(), closeTo(156.5, 0.5));

    await tester.pump(const Duration(milliseconds: 75));
    final mid = _turnPainter(tester).pose.actors.single;
    expect(mid.bodyPath, isNotNull);
    expect(mid.eyes.first.center.dy, closeTo(156.5, 0.01));
    expect(mid.bodyPath!.getBounds(), isNot(before), reason: '形状应正在平滑收回而非瞬切');
    expect(mid.center, const Offset(160, 160));

    await tester.pump(const Duration(milliseconds: 100));
    final neutral = _turnPainter(tester).pose.actors.single;
    expect(neutral.bodyPath, isNull);
    expect(neutral.width, closeTo(260, 0.01));
    expect(neutral.height, closeTo(260, 0.01));
    expect(neutral.cornerRadius, closeTo(130, 0.01));
    expect(neutral.eyes[0].center, const Offset(124, 156.5));
    expect(neutral.eyes[1].center, const Offset(194, 156.5));
    await tester.pump(const Duration(milliseconds: 200));
    expect(_turnKey('idle'), findsOneWidget);
  });

  testWidgets('tool exit retracts into thinking and snaps to neutral under reduced motion', (tester) async {
    final seed = _seedStartingWith(PetToolShapeKind.star);
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pumpWidget(_turnHost(PetMood.thinking, toolSeed: seed));
    await tester.pump();
    expect(_turnKey('thinking'), findsOneWidget);
    expect(_turnPainter(tester).pose.actors.single.eyes.first.center.dy, closeTo(156.5, 0.5));
    await tester.pump(const Duration(milliseconds: 75));
    final mid = _turnPainter(tester).pose.actors.single;
    expect(mid.eyes.first.center.dy, closeTo(156.5, 0.01));
    expect(mid.bodyPath, isNotNull, reason: '150ms 收回途中仍是形变姿态');
    await tester.pump(const Duration(milliseconds: 120));
    final settled = _turnPainter(tester).pose.actors.single;
    expect(settled.bodyPath, isNull);
    expect(settled.cornerRadius, closeTo(130, 0.01));
    expect(settled.eyes[0].center.dy, 156.5);
    expect(settled.eyes[0].center.dx, closeTo(124, 1.0));

    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed, reduced: true));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, toolSeed: seed, reduced: true));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    final snapped = _turnPainter(tester).pose.actors.single;
    expect(snapped.bodyPath, isNull);
    expect(snapped.cornerRadius, closeTo(130, 0.01));
    expect(snapped.eyes[0].center, const Offset(124, 156.5));
  });

  testWidgets('tool ending into agents finishes retract through neutral then splits without snapping', (tester) async {
    final seed = _seedStartingWith(PetToolShapeKind.triangle);
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    await tester.pumpWidget(_turnHost(PetMood.agents, toolSeed: seed));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget);
    expect(_turnPainter(tester).pose.actors.length, 1, reason: '先平滑收回工具形变');
    var sawNeutral = false;
    for (var i = 0; i < 20; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      final pose = _turnPainter(tester).pose;
      if (pose.actors.length == 1 &&
          pose.actors.single.bodyPath == null &&
          pose.actors.single.width == 260 &&
          pose.actors.single.eyes.first.center == const Offset(124, 156.5)) {
        sawNeutral = true;
      }
    }
    expect(sawNeutral, isTrue, reason: '必须先经过标准圆与平视眼睛的中间姿态');
    expect(_turnPainter(tester).pose.actors.length, 3);
    expect(_turnKey('agents'), findsOneWidget);

    // 工具收回进行中到达 agents：仍先完成收回与中性帧，再分身。
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: SizedBox())));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, toolSeed: seed));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 60));
    expect(_turnPainter(tester).pose.actors.single.bodyPath, isNotNull);
    expect(_turnPainter(tester).pose.actors.single.eyes.first.center.dy, 156.5);
    await tester.pumpWidget(_turnHost(PetMood.agents, toolSeed: seed));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 220));
    expect(_turnPainter(tester).pose.actors.length, 3);
  });

  testWidgets('初始化原地自转保持单体居中、平视水平眼位且不显示工具徽标', (tester) async {
    await tester.pumpWidget(_host(PetMood.spin));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 16));
    final first = _painter(tester).pose.actors.single;
    expect(_painter(tester).pose.actors, hasLength(1));
    expect(first.center, const Offset(160, 160));
    expect(first.width, 260);
    expect(first.eyes[0].center.dy, 156.5);
    expect(first.eyes[1].center.dy, 156.5);
    expect(_painter(tester).showToolBadge, isFalse);
    // 自转过程中主体保持原地，眼睛随时间水平移动。
    await tester.pump(const Duration(milliseconds: 300));
    final later = _painter(tester).pose.actors.single;
    expect(later.center, const Offset(160, 160));
    expect(later.width, 260);
    expect(later.eyes[0].center.dy, 156.5);
    expect(later.eyes[1].center.dy, 156.5);
    expect(later.eyes[0].center, isNot(first.eyes[0].center));
  });

  testWidgets('remounting after scrolling offscreen does not replay completion', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_turnKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 120));

    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: SizedBox())));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    await tester.pump(const Duration(milliseconds: 200));
    expect(_turnKey('idle'), findsOneWidget);

    // 顶栏组件重新挂载同样不重播。
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: SizedBox())));
    await tester.pump();
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('idle'), findsOneWidget);
    expect(_key('completed'), findsNothing);
  });

  testWidgets('TurnPetAvatar shares merge logic after agents', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.agents));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    expect(_turnKey('agents'), findsOneWidget);

    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget, reason: '合体期间保持 agents');
    await tester.pump(const Duration(milliseconds: 620));
    expect(_turnKey('idle'), findsOneWidget, reason: '默认 celebrate=false 不庆祝');
    expect(_turnKey('completed'), findsNothing);

    await tester.pumpWidget(_turnHost(PetMood.agents));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await tester.pumpWidget(_turnHost(PetMood.idle, celebrate: true));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 620));
    expect(_turnKey('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 800));
    expect(_turnKey('idle'), findsOneWidget);
  });

  testWidgets('a new turn interrupts completion immediately', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);

    await tester.pump(const Duration(milliseconds: 160));
    expect(_key('completed'), findsOneWidget);

    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    expect(_key('thinking'), findsOneWidget);
    expect(_key('completed'), findsNothing);
    await tester.pump(const Duration(milliseconds: 100));
    expect(_key('thinking'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 900));
    expect(_key('thinking'), findsOneWidget);
  });

  testWidgets('error / alert never celebrates when returning to idle', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();

    await tester.pumpWidget(_host(PetMood.alert, toolName: 'web_search'));
    await tester.pump();
    expect(_key('alert'), findsOneWidget);
    expect(_painter(tester).failedBadge, isTrue);

    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('idle'), findsOneWidget);
    expect(_key('completed'), findsNothing);
    await tester.pump(const Duration(milliseconds: 200));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('alert without tool name draws the error face without failure badge', (tester) async {
    await tester.pumpWidget(_host(PetMood.alert));
    await tester.pump();
    expect(_key('alert'), findsOneWidget);
    expect(_painter(tester).failedBadge, isFalse);
    expect(_painter(tester).showToolBadge, isFalse);
  });

  testWidgets('agents loops three balls and merges before switching state', (tester) async {
    await tester.pumpWidget(_host(PetMood.agents));
    await tester.pump();
    expect(_key('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 300));
    // 分身阶段：横排三球。
    expect(_key('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pump(const Duration(milliseconds: 900));
    // 循环阶段：正三角三球。
    expect(_key('agents'), findsOneWidget);
    expect(_painter(tester).pose.actors.length, 3);

    // 切到 thinking：先合体，期间 key 保持 agents。
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    expect(_key('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 250));
    expect(_key('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 450));
    expect(_key('thinking'), findsOneWidget);
  });

  testWidgets('agents to idle merges, plays completed, then idle', (tester) async {
    await tester.pumpWidget(_host(PetMood.agents));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    expect(_key('agents'), findsOneWidget);

    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('agents'), findsOneWidget, reason: '合体期间保持 agents');
    await tester.pump(const Duration(milliseconds: 620));
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 800));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('agents to alert merges directly to alert without celebration', (tester) async {
    await tester.pumpWidget(_host(PetMood.agents));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    await tester.pumpWidget(_host(PetMood.alert, toolName: 'terminal'));
    await tester.pump();
    expect(_key('agents'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 1200));
    expect(_key('alert'), findsOneWidget);
    expect(_key('completed'), findsNothing);
  });

  testWidgets('reduced motion snaps poses but still plays completion key', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking, reduced: true));
    await tester.pump();
    expect(_key('thinking'), findsOneWidget);
    expect(_painter(tester).pose.actors.single.width, 260);

    await tester.pumpWidget(_host(PetMood.idle, reduced: true));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 100));
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 800));
    expect(_key('idle'), findsOneWidget);
  });

  testWidgets('TickerMode disabled keeps the widget alive without errors', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking, tickerEnabled: false));
    await tester.pump();
    expect(_key('thinking'), findsOneWidget);
    await tester.pumpWidget(_host(PetMood.idle, tickerEnabled: false));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 900));
    expect(_key('completed'), findsOneWidget, reason: '被隐藏时计时也停止');
  });

  testWidgets('fast thinking → tool → newer tool seed coalesces to latest and never snaps', (tester) async {
    final seedA = _seedStartingWith(PetToolShapeKind.square);
    final seedB = _seedStartingWith(PetToolShapeKind.star);
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));
    final start = _avatarActor(tester, true);
    expect(start.width, greaterThan(260), reason: '思考已开始向 280 形变');

    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seedA));
    await tester.pump(const Duration(milliseconds: 40));
    // 旧工具请求尚未开始就被更晚的 seed 覆盖，只衔接最新 seed。
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seedB));
    await tester.pump();

    var previous = _avatarActor(tester, true);
    var neutralSeen = false;
    var reachedTool = false;
    final seedBStart = resolveToolMorphFrame(0, toolSeed: seedB).path.getBounds();
    for (var i = 0; i < 160; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      final pose = _turnPainter(tester).pose;
      expect(pose.actors.length, 1);
      final actor = pose.actors.single;
      // 连续采样：没有硬复位 / 单帧大跳变（每 16ms 位移和尺寸变化应平滑）。
      expect((actor.center - previous.center).distance, lessThan(12), reason: 'frame $i center jump');
      expect((actor.width - previous.width).abs(), lessThan(12), reason: 'frame $i width jump');
      for (var e = 0; e < 2; e++) {
        expect((actor.eyes[e].center - previous.eyes[e].center).distance, lessThan(12), reason: 'frame $i eye jump');
        expect((actor.eyes[e].center.dy - 156.5).abs(), lessThan(22), reason: '平视/中间过渡不长期偏离中线');
      }
      if (actor.bodyPath == null &&
          actor.width == 260 &&
          actor.eyes[0].center == const Offset(124, 156.5) &&
          actor.eyes[1].center == const Offset(194, 156.5)) {
        neutralSeen = true;
      }
      if (actor.bodyPath != null &&
          (actor.bodyPath!.getBounds().width - seedBStart.width).abs() < 5 &&
          (actor.bodyPath!.getBounds().height - seedBStart.height).abs() < 5) {
        reachedTool = true;
      }
      previous = actor;
    }
    expect(neutralSeen, isTrue, reason: '必须经过标准圆 + 平视待机眼睛中间帧');
    expect(reachedTool, isTrue, reason: '最终进入最新 seed 的工具动画');
    expect(_turnKey('tool'), findsOneWidget);
  });

  testWidgets('tool seed switch finishes old seed phase including expansion rebound, then enters latest seed', (
    tester,
  ) async {
    final seedA = _seedStartingWith(PetToolShapeKind.square);
    final seedB = _seedStartingWith(PetToolShapeKind.star);
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seedA));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 560)); // 圆角方膨胀帧附近
    final before = _avatarActor(tester, true).bodyPath!.getBounds();
    expect(before.width, greaterThan(265), reason: '应处于膨胀帧');

    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seedB));
    await tester.pump(const Duration(milliseconds: 100));
    final stillOld = _avatarActor(tester, true).bodyPath!.getBounds();
    // 旧 seed 的 1.48s 内部形变尚未结束：仍在旧相位（膨胀收尾/停留），不是新 seed 首帧。
    expect(petToolMorphFinishTime(0.66, toolSeed: seedA), closeTo(1.48, 1e-6));
    final seedBStart = resolveToolMorphFrame(0, toolSeed: seedB).path.getBounds();
    expect((stillOld.width - seedBStart.width).abs() > 1 || (stillOld.height - seedBStart.height).abs() > 1, isTrue);
    expect(_turnKey('tool'), findsOneWidget);

    // 连续采样：旧形状先完整膨胀/收缩回正，再经标准圆进入新 seed。
    var neutralSeen = false;
    var sawNormalSquare = false;
    var reachedLatest = false;
    for (var i = 0; i < 180; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      final actor = _avatarActor(tester, true);
      if (actor.bodyPath == null) {
        expect(actor.width, closeTo(260, 0.01));
        expect(actor.eyes[0].center, const Offset(124, 156.5));
        expect(actor.eyes[1].center, const Offset(194, 156.5));
        neutralSeen = true;
      } else {
        final bounds = actor.bodyPath!.getBounds();
        if ((bounds.width - 260).abs() < 2 && (bounds.height - 260).abs() < 2) sawNormalSquare = true;
        if ((bounds.width - seedBStart.width).abs() < 2 && (bounds.height - seedBStart.height).abs() < 2) {
          reachedLatest = true;
        }
      }
      // 工具眼位始终在平视中线。
      expect(actor.eyes[0].center.dy, closeTo(156.5, 0.01));
      expect(actor.eyes[1].center.dy, closeTo(156.5, 0.01));
    }
    expect(sawNormalSquare, isTrue, reason: '旧 seed 的膨胀/收缩回弹在切换种子后仍完整走完');
    expect(neutralSeen, isTrue, reason: '旧工具收回终点是标准圆 + 平视眼睛');
    expect(reachedLatest, isTrue, reason: '之后仅启动最新的 seedB');
  });

  testWidgets('mid-tool morph switching to idle completes expansion and rebound before neutral', (tester) async {
    final seed = _seedStartingWith(PetToolShapeKind.star);
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', toolSeed: seed));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 560)); // 星形膨胀中（0.5–0.62s）
    await tester.pumpWidget(_turnHost(PetMood.idle, toolSeed: seed));
    await tester.pump();

    var sawExpanded = false;
    var sawNeutral = false;
    for (var i = 0; i < 150; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      final pose = _turnPainter(tester).pose;
      final actor = pose.actors.single;
      expect(actor.eyes[0].center.dy, closeTo(156.5, 0.01));
      expect(actor.eyes[1].center.dy, closeTo(156.5, 0.01));
      if (actor.bodyPath != null) {
        final bounds = actor.bodyPath!.getBounds();
        if (bounds.width > 272) sawExpanded = true;
      } else if (actor.width == 260 && actor.eyes[0].center == const Offset(124, 156.5)) {
        sawNeutral = true;
      }
    }
    expect(sawExpanded, isTrue, reason: '已开始的膨胀必须完整到达膨胀帧');
    expect(sawNeutral, isTrue, reason: '膨胀+收缩回弹后经标准圆平视中间帧收回待机');
    expect(petToolMorphFinishTime(0.56, toolSeed: seed), greaterThan(0.56));
  });

  testWidgets('completion hop interrupted by new turn lands first, then goes through neutral to thinking', (
    tester,
  ) async {
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('completed'), findsOneWidget);
    // 先让已经开始的思考段落与中性过渡走完，轻跳开始后再切入新回合。
    var airborne = 160.0;
    for (var i = 0; i < 120 && airborne >= 159.9; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      airborne = _avatarActor(tester, false).center.dy;
    }
    expect(airborne, lessThan(160));

    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    expect(_key('thinking'), findsOneWidget);
    var landed = false;
    var maxDy = 0.0;
    for (var i = 0; i < 40; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      final actor = _avatarActor(tester, false);
      maxDy = actor.center.dy > maxDy ? actor.center.dy : maxDy;
      if (actor.center == const Offset(160, 160) &&
          actor.width == 260 &&
          actor.eyes[0].center == const Offset(124, 156.5)) {
        landed = true;
      }
      expect(actor.eyes[0].center.dy, closeTo(actor.eyes[1].center.dy, 0.001));
    }
    expect(landed, isTrue, reason: '已开始的轻跳自然落定后才进入下一个状态');
    expect(maxDy, closeTo(160, 0.001));
    // 不会再次触发第二次庆祝轻跳。
    expect(_key('completed'), findsNothing);
  });

  testWidgets('agents loop leave merges from current ball pose without a snap', (tester) async {
    await tester.pumpWidget(_host(PetMood.agents));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 900)); // 分身完成，进入循环中段
    final before = _painter(tester).pose.actors;
    expect(before, hasLength(3));
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 32));
    final after = _painter(tester).pose.actors;
    expect(after, hasLength(3));
    // 合体从离开瞬间的三球实际位置起跳，不切回固定起始槽位。
    final b0 = before.map((a) => a.center).toList();
    final a0 = after.map((a) => a.center).toList();
    for (var i = 0; i < 3; i++) {
      expect((a0[i] - b0[i]).distance, lessThan(35), reason: '合体起始应连续于离开时相位');
    }
  });

  testWidgets('background pause freezes transition progress and resume continues from same phase', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    await tester.pumpWidget(
      _turnHost(PetMood.tool, toolName: 'terminal', toolSeed: _seedStartingWith(PetToolShapeKind.square)),
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    final beforePause = _turnPainter(tester).pose.actors.single;

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    final duringPause = _turnPainter(tester).pose.actors.single;
    expect(duringPause.width, closeTo(beforePause.width, 0.001));
    expect(duringPause.eyes[0].center, beforePause.eyes[0].center);

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 64));
    final afterResume = _turnPainter(tester).pose.actors.single;
    expect(afterResume.width, isNot(beforePause.width));
  });

  testWidgets('mood key marker does not recreate CustomPaint / RepaintBoundary subtree', (tester) async {
    await tester.pumpWidget(_host(PetMood.thinking));
    await tester.pump();
    final paintFinder = find.descendant(of: find.byType(MiniPetAvatar), matching: find.byType(CustomPaint));
    final repaintFinder = find.descendant(of: find.byType(MiniPetAvatar), matching: find.byType(RepaintBoundary));
    final paintBefore = tester.element(paintFinder);
    final repaintBefore = tester.element(repaintFinder);
    await tester.pumpWidget(_host(PetMood.tool, toolName: 'terminal', toolSeed: 3));
    await tester.pump();
    expect(identical(tester.element(paintFinder), paintBefore), isTrue);
    expect(identical(tester.element(repaintFinder), repaintBefore), isTrue);
  });
}
