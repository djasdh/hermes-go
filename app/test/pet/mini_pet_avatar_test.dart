// 顶栏 42×42 与轮次 40×40 小宠物：情绪 key、工具徽标分类、完成动画与中断、
// 失败不庆祝、显式 celebrate 控制、工具收回过渡、seed 重置、agents 合体与重新挂载。

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/mini_pet_avatar.dart';
import 'package:hermes_go/pet/pet_theme.dart';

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

  testWidgets('renders 42x42 with mood key and tool badge kind', (tester) async {
    await tester.pumpWidget(_host(PetMood.idle));
    await tester.pump();
    expect(_key('idle'), findsOneWidget);
    expect(tester.getSize(find.byType(MiniPetAvatar)), const Size(42, 42));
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

  testWidgets('TurnPetAvatar is a sibling with 40x40 size, turn keys, and no badges', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(find.byType(MiniPetAvatar), findsNothing);
    expect(tester.getSize(find.byType(TurnPetAvatar)), const Size(40, 40));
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

    // 两个组件同时出现时按具体类型区分，顶栏保留 42×42 与徽标能力。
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
    expect(tester.getSize(find.byType(MiniPetAvatar)), const Size(42, 42));
    expect(tester.getSize(find.byType(TurnPetAvatar)), const Size(40, 40));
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
    await tester.pump(const Duration(milliseconds: 800));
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

  testWidgets('tool exit smoothly retracts to circle over about 150ms', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    double eyeY() => _turnPainter(tester).pose.actors.single.eyes.first.center.dy;
    expect(eyeY(), closeTo(156.5, 0.01));

    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    expect(eyeY(), closeTo(156.5, 0.5));

    await tester.pump(const Duration(milliseconds: 75));
    expect(eyeY(), closeTo(126.5, 1));

    await tester.pump(const Duration(milliseconds: 100));
    expect(eyeY(), closeTo(96.5, 0.01));
    await tester.pump(const Duration(milliseconds: 200));
    expect(_turnKey('idle'), findsOneWidget);
  });

  testWidgets('tool exit retracts into thinking and snaps under reduced motion', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pumpWidget(_turnHost(PetMood.thinking));
    await tester.pump();
    expect(_turnKey('thinking'), findsOneWidget);
    expect(_turnPainter(tester).pose.actors.single.eyes.first.center.dy, closeTo(156.5, 0.5));
    await tester.pump(const Duration(milliseconds: 75));
    expect(_turnPainter(tester).pose.actors.single.eyes.first.center.dy, closeTo(126.5, 1));
    await tester.pump(const Duration(milliseconds: 100));
    expect(_turnPainter(tester).pose.actors.single.cornerRadius, closeTo(130, 0.01));

    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal', reduced: true));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle, reduced: true));
    await tester.pump();
    expect(_turnKey('idle'), findsOneWidget);
    expect(_turnKey('completed'), findsNothing);
    expect(_turnPainter(tester).pose.actors.single.cornerRadius, closeTo(130, 0.01));
  });

  testWidgets('tool ending into agents takes priority over the tool retract transition', (tester) async {
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 80));
    await tester.pumpWidget(_turnHost(PetMood.agents));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget);
    expect(_turnKey('tool'), findsNothing);
    expect(_turnPainter(tester).pose.actors.length, 3);

    // 工具收回进行中到达 agents 也立即让位。
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: SizedBox())));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.tool, toolName: 'terminal'));
    await tester.pump();
    await tester.pumpWidget(_turnHost(PetMood.idle));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 60));
    expect(_turnPainter(tester).pose.actors.single.eyes.first.center.dy, inExclusiveRange(96.5, 156.5));
    await tester.pumpWidget(_turnHost(PetMood.agents));
    await tester.pump();
    expect(_turnKey('agents'), findsOneWidget);
    expect(_turnPainter(tester).pose.actors.length, 3);
  });

  testWidgets('初始化转圈保持单体且不显示工具徽标', (tester) async {
    await tester.pumpWidget(_host(PetMood.spin));
    await tester.pump(const Duration(milliseconds: 300));
    expect(_painter(tester).pose.actors, hasLength(1));
    expect(_painter(tester).showToolBadge, isFalse);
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
    await tester.pump(const Duration(milliseconds: 700));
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
}
