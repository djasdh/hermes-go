import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_process_summary.dart';
import 'package:hermes_go/ui/hermes/hermes_thinking_panel.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/ui/chat_harness.dart';

// 吉祥物会持续绘制，真实聊天页里不能依赖 pumpAndSettle；按固定帧推进布局与路由动画。
Future<void> _advance(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  await tester.pump();
}

Future<void> _settleRequest(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
  await tester.pump();
}

Future<void> _unmount(WidgetTester tester) async {
  await tester.pumpWidget(const SizedBox.shrink());
  await _advance(tester);
}

Future<void> _sendMessage(WidgetTester tester, String text) async {
  final field = find.byType(TextField);
  expect(field, findsOneWidget);
  await tester.tap(field);
  await tester.pump();
  await tester.enterText(field, text);
  await tester.pump();
  await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
  await _settleRequest(tester);
}

Future<void> _enterDraft(WidgetTester tester, String draft) async {
  final field = find.byType(TextField);
  expect(field, findsOneWidget);
  await tester.tap(field);
  await tester.pump();
  await tester.enterText(field, draft);
  await _advance(tester);
  expect(tester.widget<TextField>(field).controller!.text, draft);
}

Future<void> _openAndCloseMenu(WidgetTester tester) async {
  await tester.tap(find.byTooltip('更多'));
  await _advance(tester);
  expect(find.text('智能画布').hitTestable(), findsOneWidget, reason: '更多菜单应打开且可操作');
  await tester.binding.handlePopRoute();
  await _advance(tester);
  expect(find.byType(BottomSheet), findsNothing);
}

Future<void> _openAndCloseKeyboard(WidgetTester tester, {required String draft, String? reason}) async {
  tester.view.viewInsets = FakeViewPadding(bottom: 260 * tester.view.devicePixelRatio);
  await _advance(tester);
  expect(tester.takeException(), isNull, reason: reason ?? '键盘打开时不应发生布局异常');
  final field = find.byType(TextField);
  expect(field, findsOneWidget);
  expect(field.hitTestable(), findsOneWidget, reason: '键盘打开时输入框应可达');
  expect(tester.widget<TextField>(field).controller!.text, draft);
  expect(find.byIcon(Icons.arrow_upward_rounded).hitTestable(), findsOneWidget, reason: '键盘打开时发送应可达');
  tester.view.resetViewInsets();
  await _advance(tester);
  expect(tester.takeException(), isNull, reason: '键盘收起后不应发生布局异常');
  expect(tester.widget<TextField>(field).controller!.text, draft);
  expect(find.byType(BottomSheet), findsNothing);
}

Future<void> _expandSummaryAndCollapseThought(WidgetTester tester) async {
  final summaryToggle = find.byKey(const ValueKey('hermes-process-summary-toggle'));
  expect(summaryToggle, findsOneWidget);
  await tester.tap(summaryToggle);
  await _advance(tester);
  expect(tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary)).expanded, isTrue);
  final collapse = find.byTooltip('收起思考过程');
  expect(collapse, findsOneWidget);
  await tester.tap(collapse);
  await _advance(tester);
  final panelFinder = find.byType(HermesThinkingPanel);
  expect(panelFinder, findsOneWidget);
  expect(tester.widget<HermesThinkingPanel>(panelFinder).expanded, isFalse);
  expect(find.byTooltip('展开思考过程'), findsOneWidget);
  expect(find.descendant(of: panelFinder, matching: find.byType(SelectableText)), findsNothing);
}

void _turnFrame(
  ChatHarness chat, {
  required bool busy,
  required List<Object?> messages,
  Map<String, Object?> patch = const {},
}) {
  chat.events.changed(
    patch: {'busy': busy, 'model': 'm0', 'provider': 'auto', 'executionGeneration': 1, ...patch},
    messages: messages,
  );
}

Map<String, Object?> _captureObservable(WidgetTester tester, ChatHarness chat) {
  final fieldFinder = find.byType(TextField);
  expect(fieldFinder, findsOneWidget, reason: '聊天页应只有一个主输入框');
  final field = tester.widget<TextField>(fieldFinder);
  final summaryFinder = find.byType(HermesProcessSummary);
  final thinkingFinder = find.byType(HermesThinkingPanel);
  final summary = summaryFinder.evaluate().isEmpty ? null : tester.widget<HermesProcessSummary>(summaryFinder);
  final thinking = thinkingFinder.evaluate().isEmpty ? null : tester.widget<HermesThinkingPanel>(thinkingFinder);

  final actions = <String, bool>{};
  for (final entry in <String, Finder>{
    '历史会话': find.byTooltip('历史会话'),
    'Live 语音': find.byTooltip('Live 语音'),
    '更多': find.byTooltip('更多'),
    '输入框': fieldFinder,
  }.entries) {
    expect(entry.value, findsOneWidget, reason: '缺少入口：${entry.key}');
    expect(entry.value.hitTestable(), findsOneWidget, reason: '入口不可达：${entry.key}');
    actions[entry.key] = true;
  }
  final sendFinder = find.byIcon(Icons.arrow_upward_rounded);
  if (sendFinder.evaluate().isNotEmpty) {
    expect(sendFinder, findsOneWidget, reason: '发送入口应唯一');
    expect(sendFinder.hitTestable(), findsOneWidget, reason: '发送入口不可达');
    actions['发送'] = true;
  }
  final addFinder = find.byTooltip('上传图片');
  if (addFinder.evaluate().isNotEmpty) {
    expect(addFinder, findsOneWidget, reason: '上传入口应唯一');
    expect(addFinder.hitTestable(), findsOneWidget, reason: '上传入口不可达');
    actions['上传图片'] = true;
  }
  if (summary != null) {
    final toggle = find.byKey(const ValueKey('hermes-process-summary-toggle'));
    expect(toggle, findsOneWidget);
    expect(toggle.hitTestable(), findsOneWidget, reason: '过程摘要开关不可达');
    actions['过程摘要'] = true;
  }
  if (thinking != null) {
    final toggleTooltip = thinking.expanded == true ? '收起思考过程' : '展开思考过程';
    final toggle = find.descendant(of: thinkingFinder, matching: find.byTooltip(toggleTooltip));
    expect(toggle, findsOneWidget, reason: '思考面板开关提示与展开状态不一致');
    expect(toggle.hitTestable(), findsOneWidget, reason: '思考面板开关不可达');
    actions['思考开关'] = true;
  }

  return {
    'draft': field.controller?.text,
    'messages': [
      for (final message in chat.controller.messages)
        {
          'id': message.id,
          'role': message.role.name,
          'text': message.text,
          'reasoning': message.reasoning,
          'running': message.running,
          'queued': message.queued,
          'failed': message.failed,
          'interrupted': message.interrupted,
        },
    ],
    'summaryLabel': summary?.label,
    'summaryExpanded': summary?.expanded,
    'thinkingText': thinking?.text,
    'thinkingActive': thinking?.active,
    'thinkingExpanded': thinking?.expanded,
    'thinkingBodyCount': find.descendant(of: thinkingFinder, matching: find.byType(SelectableText)).evaluate().length,
    'actions': actions,
    'turnRunning': chat.controller.turnRunning,
    'error': chat.controller.error,
  };
}

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });

  testWidgets('变形：流式思考跨菜单键盘与手动折叠，等价顺序产生相同草稿消息与可达操作', (tester) async {
    const draft = '草稿第一行\n草稿第二行\n草稿第三行';

    Future<Map<String, Object?>> run({required bool uiBetweenFrames}) async {
      final chat = await mountChat(tester);
      await _sendMessage(tester, '请分析这个方案');
      expect(chat.controller.sessionId, 's1');

      final user = userMessage('u1', '请分析这个方案');
      _turnFrame(
        chat,
        busy: true,
        messages: [
          user,
          assistantMessage('a1', reasoning: '第一段思考'),
        ],
      );
      await _advance(tester);

      if (uiBetweenFrames) {
        await _expandSummaryAndCollapseThought(tester);
        await _enterDraft(tester, draft);
        await _openAndCloseMenu(tester);
        _turnFrame(
          chat,
          busy: true,
          messages: [
            user,
            assistantMessage('a1', reasoning: '第一段思考\n第二段思考'),
          ],
        );
        await _advance(tester);
        expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isFalse);
        await _openAndCloseKeyboard(tester, draft: draft, reason: '流式思考与折叠面板在场时键盘打开不应异常');
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: '第一段思考\n第二段思考', text: '最终回答：方案可行。'),
          ],
        );
        await _advance(tester);
      } else {
        _turnFrame(
          chat,
          busy: true,
          messages: [
            user,
            assistantMessage('a1', reasoning: '第一段思考\n第二段思考'),
          ],
        );
        await _advance(tester);
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: '第一段思考\n第二段思考', text: '最终回答：方案可行。'),
          ],
        );
        await _advance(tester);
        await _expandSummaryAndCollapseThought(tester);
        await _enterDraft(tester, draft);
        await _openAndCloseMenu(tester);
        await _openAndCloseKeyboard(tester, draft: draft, reason: '终态后键盘打开不应异常');
      }

      expect(chat.controller.turnRunning, isFalse);
      expect(chat.controller.messages.map((message) => message.text).toList(), ['请分析这个方案', '最终回答：方案可行。']);
      expect(chat.controller.messages.last.reasoning, '第一段思考\n第二段思考');
      final summary = tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary));
      expect(summary.label, '1 thought');
      expect(summary.expanded, isTrue);
      final thinkingFinder = find.byType(HermesThinkingPanel);
      expect(thinkingFinder, findsOneWidget);
      expect(tester.widget<HermesThinkingPanel>(thinkingFinder).expanded, isFalse, reason: '手动收起不应被后续流式更新重置');
      expect(find.byTooltip('展开思考过程'), findsOneWidget);
      expect(find.descendant(of: thinkingFinder, matching: find.byType(SelectableText)), findsNothing);
      expect(find.textContaining('最终回答：方案可行。', findRichText: true), findsOneWidget);

      final state = _captureObservable(tester, chat);
      expect(state['draft'], draft);
      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await _settleRequest(tester);
      final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
      expect(submits, hasLength(2));
      expect(submits.last.params['text'], draft);
      expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
      return {...state, 'submittedDraft': submits.last.params['text']};
    }

    final interleaved = await run(uiBetweenFrames: true);
    await _unmount(tester);
    final sequential = await run(uiBetweenFrames: false);
    expect(interleaved, equals(sequential));
  });

  testWidgets('变形：流式增量与一次终态快照渲染等价，展开收起思考后结果一致', (tester) async {
    Future<Map<String, Object?>> run({required bool incremental}) async {
      final chat = await mountChat(tester);
      await _sendMessage(tester, '请推理');
      final user = userMessage('u1', '请推理');
      const finalReasoning = '推理一\n推理二';
      const finalAnswer = '回答片段继续，完成。';

      if (incremental) {
        for (final frame in <(String, String?)>[
          ('推理一', null),
          ('推理一\n推理二', null),
          ('推理一\n推理二', '回答片段'),
          ('推理一\n推理二', '回答片段继续'),
        ]) {
          _turnFrame(
            chat,
            busy: true,
            messages: [
              user,
              assistantMessage('a1', reasoning: frame.$1, text: frame.$2),
            ],
          );
          await _advance(tester);
        }
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: finalReasoning, text: finalAnswer),
          ],
        );
      } else {
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: finalReasoning, text: finalAnswer),
          ],
        );
      }
      await _advance(tester);

      expect(chat.controller.messages.map((message) => message.text).toList(), ['请推理', finalAnswer]);
      expect(chat.controller.messages.last.reasoning, finalReasoning);
      final summary = tester.widget<HermesProcessSummary>(find.byType(HermesProcessSummary));
      expect(summary.label, '1 thought');
      expect(summary.expanded, isFalse);
      expect(find.byType(HermesThinkingPanel), findsNothing);
      expect(find.textContaining(finalAnswer, findRichText: true), findsOneWidget);
      final collapsed = _captureObservable(tester, chat);

      await tester.tap(find.byKey(const ValueKey('hermes-process-summary-toggle')));
      await _advance(tester);
      final thinkingFinder = find.byType(HermesThinkingPanel);
      expect(thinkingFinder, findsOneWidget);
      expect(tester.widget<HermesThinkingPanel>(thinkingFinder).expanded, isTrue);
      expect(find.descendant(of: thinkingFinder, matching: find.byType(SelectableText)), findsOneWidget);

      await tester.tap(find.byTooltip('收起思考过程'));
      await _advance(tester);
      expect(tester.widget<HermesThinkingPanel>(thinkingFinder).expanded, isFalse);
      expect(find.descendant(of: thinkingFinder, matching: find.byType(SelectableText)), findsNothing);
      expect(find.textContaining(finalAnswer, findRichText: true), findsOneWidget);
      final toggled = _captureObservable(tester, chat);
      return {'collapsed': collapsed, 'toggled': toggled};
    }

    final incremental = await run(incremental: true);
    await _unmount(tester);
    final single = await run(incremental: false);
    expect(incremental, equals(single));
  });

  testWidgets('变形：320dp 下菜单与键盘互换并穿插流式更新，草稿、消息与可达操作不变', (tester) async {
    const draft = '第一行\n第二行\n第三行';

    Future<Map<String, Object?>> run({required bool menuFirst}) async {
      final chat = await mountChat(tester);
      tester.view.physicalSize = const Size(320, 568) * tester.view.devicePixelRatio;
      await _advance(tester);
      await _sendMessage(tester, '流式问题');
      final user = userMessage('u1', '流式问题');
      _turnFrame(
        chat,
        busy: true,
        messages: [
          user,
          assistantMessage('a1', reasoning: '处理第一段'),
        ],
      );
      await _advance(tester);
      await _enterDraft(tester, draft);
      final before = _captureObservable(tester, chat);
      expect(before['draft'], draft);

      Future<void> streamSecond() async {
        _turnFrame(
          chat,
          busy: true,
          messages: [
            user,
            assistantMessage('a1', reasoning: '处理第一段\n处理第二段'),
          ],
        );
        await _advance(tester);
        expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, draft);
      }

      if (menuFirst) {
        await _openAndCloseMenu(tester);
        await streamSecond();
        await _openAndCloseKeyboard(tester, draft: draft, reason: '320dp 流式更新后键盘打开不应异常');
      } else {
        await _openAndCloseKeyboard(tester, draft: draft, reason: '320dp 键盘打开不应异常');
        await streamSecond();
        await _openAndCloseMenu(tester);
      }

      _turnFrame(
        chat,
        busy: false,
        messages: [
          user,
          assistantMessage('a1', reasoning: '处理第一段\n处理第二段', text: '流式完成'),
        ],
      );
      await _advance(tester);
      expect(chat.controller.messages.map((message) => message.text).toList(), ['流式问题', '流式完成']);
      expect(chat.controller.messages.last.reasoning, '处理第一段\n处理第二段');
      expect(find.textContaining('流式完成', findRichText: true), findsOneWidget);
      final after = _captureObservable(tester, chat);
      expect(after['draft'], draft);
      expect(after['actions'], before['actions']);
      expect(after['summaryExpanded'], isFalse);

      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await _settleRequest(tester);
      final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
      expect(submits, hasLength(2));
      expect(submits.last.params['text'], draft);
      return {...after, 'submittedDraft': submits.last.params['text']};
    }

    final menuFirst = await run(menuFirst: true);
    await _unmount(tester);
    final keyboardFirst = await run(menuFirst: false);
    expect(menuFirst, equals(keyboardFirst));
  });

  testWidgets('变形：流式更新期间审批、草稿、菜单与键盘互换顺序后结果一致', (tester) async {
    const draft = '审批后补充草稿\n第二行';
    const approvalId = 'req-1';

    Map<String, Object?> approval() => {
      'kind': 'approval',
      'prompt_id': approvalId,
      'session_id': 's1',
      'execution_generation': 1,
      'approvalKind': 'command',
      'command': 'echo hermes-approval',
      'description': '执行测试命令',
      'choices': ['once', 'session', 'deny'],
    };

    Future<Map<String, Object?>> run({required bool approveFirst}) async {
      final chat = await mountChat(tester);
      await _sendMessage(tester, '执行命令');
      final user = userMessage('u1', '执行命令');
      _turnFrame(
        chat,
        busy: true,
        patch: {
          'prompts': [approval()],
        },
        messages: [
          user,
          assistantMessage('a1', reasoning: '准备命令'),
        ],
      );
      await _advance(tester);
      expect(find.text('需要授权：执行命令'), findsOneWidget);
      expect(find.text('echo hermes-approval'), findsOneWidget);
      expect(find.text('允许一次').hitTestable(), findsOneWidget);
      expect(find.text('本会话允许').hitTestable(), findsOneWidget);
      expect(find.text('拒绝').hitTestable(), findsOneWidget);

      Future<void> approve() async {
        await tester.tap(find.text('允许一次'));
        await _advance(tester);
        _turnFrame(
          chat,
          busy: true,
          patch: {'prompts': <Object?>[]},
          messages: [
            user,
            assistantMessage('a1', reasoning: '准备命令\n已获授权'),
          ],
        );
        await _advance(tester);
        expect(find.text('需要授权：执行命令'), findsNothing);
      }

      if (approveFirst) {
        await approve();
        await _enterDraft(tester, draft);
        await _openAndCloseMenu(tester);
        await _openAndCloseKeyboard(tester, draft: draft, reason: '审批后键盘打开不应异常');
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: '准备命令\n已获授权', text: '命令已完成'),
          ],
        );
        await _advance(tester);
      } else {
        await _enterDraft(tester, draft);
        await _openAndCloseMenu(tester);
        _turnFrame(
          chat,
          busy: true,
          patch: {
            'prompts': [approval()],
          },
          messages: [
            user,
            assistantMessage('a1', reasoning: '准备命令\n仍在运行'),
          ],
        );
        await _advance(tester);
        expect(find.text('需要授权：执行命令').hitTestable(), findsOneWidget);
        expect(find.text('允许一次').hitTestable(), findsOneWidget);
        expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, draft);
        await _openAndCloseKeyboard(tester, draft: draft, reason: '审批卡与草稿在场时键盘打开不应异常');
        expect(find.text('需要授权：执行命令').hitTestable(), findsOneWidget, reason: '键盘与菜单往返后审批卡仍应可达');
        expect(find.text('允许一次').hitTestable(), findsOneWidget);
        await approve();
        _turnFrame(
          chat,
          busy: false,
          messages: [
            user,
            assistantMessage('a1', reasoning: '准备命令\n已获授权', text: '命令已完成'),
          ],
        );
        await _advance(tester);
      }

      expect(chat.controller.pendingPrompts, isEmpty);
      expect(chat.controller.messages.map((message) => message.text).toList(), ['执行命令', '命令已完成']);
      expect(chat.controller.messages.last.reasoning, '准备命令\n已获授权');
      expect(find.text('需要授权：执行命令'), findsNothing);
      expect(find.textContaining('命令已完成', findRichText: true), findsOneWidget);
      final state = _captureObservable(tester, chat);
      expect(state['draft'], draft);
      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await _settleRequest(tester);
      final submits = chat.runtime.requests.where((request) => request.method == 'prompt.submit').toList();
      expect(submits, hasLength(2));
      expect(submits.last.params['text'], draft);
      return {...state, 'submittedDraft': submits.last.params['text']};
    }

    final approveFirst = await run(approveFirst: true);
    await _unmount(tester);
    final approveLater = await run(approveFirst: false);
    expect(approveFirst, equals(approveLater));
  });

  testWidgets('审批卡、多行草稿与键盘同时出现在 320dp 窄屏仍不溢出且可操作', (tester) async {
    final chat = await mountChat(tester);
    tester.view.physicalSize = const Size(320, 568) * tester.view.devicePixelRatio;
    await _advance(tester);
    await _sendMessage(tester, '执行命令');

    _turnFrame(
      chat,
      busy: true,
      patch: {
        'prompts': [
          {
            'kind': 'approval',
            'prompt_id': 'req-narrow',
            'session_id': 's1',
            'execution_generation': 1,
            'approvalKind': 'command',
            'command': 'echo hermes-narrow',
            'description': '执行窄屏测试命令',
            'choices': ['once', 'session', 'deny'],
          },
        ],
      },
      messages: [
        userMessage('u1', '执行命令'),
        assistantMessage('a1', reasoning: '准备命令'),
      ],
    );
    await _advance(tester);
    expect(find.text('需要授权：执行命令').hitTestable(), findsOneWidget);
    await _enterDraft(tester, '第一行\n第二行\n第三行');
    expect(find.text('允许一次').hitTestable(), findsOneWidget);

    tester.view.viewInsets = FakeViewPadding(bottom: 260 * tester.view.devicePixelRatio);
    await _advance(tester);
    expect(tester.takeException(), isNull, reason: '审批卡、三行草稿与键盘同时出现时窄屏不应溢出');
    expect(find.text('需要授权：执行命令').hitTestable(), findsOneWidget, reason: '键盘打开时审批标题仍应可达');
    expect(find.text('允许一次').hitTestable(), findsOneWidget, reason: '键盘打开时审批按钮仍应可达');
    expect(find.byIcon(Icons.arrow_upward_rounded).hitTestable(), findsOneWidget, reason: '键盘打开时发送仍应可达');
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '第一行\n第二行\n第三行');

    tester.view.resetViewInsets();
    await _advance(tester);
    expect(tester.takeException(), isNull);
    expect(find.text('允许一次').hitTestable(), findsOneWidget);
  });

  testWidgets('变形：流式更新中重连往返与不重连产生相同草稿、消息和可达操作', (tester) async {
    const draft = '重连期间草稿';

    Future<Map<String, Object?>> run({required bool reconnect}) async {
      final chat = await mountChat(tester);
      await _sendMessage(tester, '请继续');
      final user = userMessage('u1', '请继续');
      _turnFrame(
        chat,
        busy: true,
        messages: [
          user,
          assistantMessage('a1', reasoning: '重连前思考'),
        ],
      );
      await _advance(tester);
      await _expandSummaryAndCollapseThought(tester);
      await _enterDraft(tester, draft);

      if (reconnect) {
        chat.runtime.emit({
          'type': 'bridge',
          'event': 'connection.state',
          'data': {'state': 'reconnecting', 'epoch': 'epoch-1'},
        });
        await _advance(tester);
        expect(chat.controller.status.connection, 'reconnecting');
        expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, draft);
        expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isFalse);

        chat.runtime.emit({
          'type': 'bridge',
          'event': 'connection.state',
          'data': {'state': 'connected', 'epoch': 'epoch-1'},
        });
        await _advance(tester);
        expect(chat.controller.status.connection, 'connected');
        expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, draft);
        expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isFalse);
      }

      _turnFrame(
        chat,
        busy: true,
        messages: [
          user,
          assistantMessage('a1', reasoning: '重连前思考\n重连后继续'),
        ],
      );
      await _advance(tester);
      expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isFalse);

      _turnFrame(
        chat,
        busy: false,
        messages: [
          user,
          assistantMessage('a1', reasoning: '重连前思考\n重连后继续', text: '最终完成'),
        ],
      );
      await _advance(tester);
      expect(chat.controller.status.connection, 'connected');
      expect(chat.controller.turnRunning, isFalse);
      expect(chat.controller.messages.map((message) => message.text).toList(), ['请继续', '最终完成']);
      expect(chat.controller.messages.last.reasoning, '重连前思考\n重连后继续');
      expect(tester.widget<HermesThinkingPanel>(find.byType(HermesThinkingPanel)).expanded, isFalse);
      expect(find.textContaining('最终完成', findRichText: true), findsOneWidget);
      final state = _captureObservable(tester, chat);
      expect(state['draft'], draft);
      return state;
    }

    final withReconnect = await run(reconnect: true);
    await _unmount(tester);
    final baseline = await run(reconnect: false);
    expect(withReconnect, equals(baseline));
  });
}
