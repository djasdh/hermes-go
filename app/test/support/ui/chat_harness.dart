import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/assistant/live_binding.dart';
import 'package:hermes_go/ui/hermes/hermes_chat_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';

const connectedStatus = HermesRuntimeStatus(
  phase: HermesRuntimePhase.running,
  connection: 'connected',
  canonical: true,
  profileId: 'default',
);

Map<String, Object?> sessionSnapshot() => {
  'session_id': 's1',
  'stored_session_id': 's1',
  'revision': 1,
  'execution_generation': 1,
  'info': {'model': 'm0', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
  'desktopState': {
    'epoch': 'epoch-1',
    'profile': 'default',
    'session_id': 's1',
    'stored_session_id': 's1',
    'version': 1,
    'state': {
      'messages': <Object?>[],
      'busy': false,
      'model': 'm0',
      'provider': 'auto',
      'revision': 1,
      'executionGeneration': 1,
      'title': '',
      'prompts': <Object?>[],
      'queue': <Object?>[],
    },
  },
};

class FakeRuntime extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  final requests = <({String method, Map<String, Object?> params})>[];
  HermesRuntimeStatus statusValue = connectedStatus;
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onRequest;

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => statusValue;

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  @override
  Future<Object?> bridgeCall(String method, [Map<String, Object?>? params]) async {
    final safe = params ?? const <String, Object?>{};
    if (method == 'desktop.request') {
      final rpc = safe['method'] as String? ?? '';
      final raw = safe['params'];
      final inner = raw is Map ? raw.cast<String, Object?>() : const <String, Object?>{};
      requests.add((method: rpc, params: inner));
      final handler = onRequest;
      if (handler != null) return handler(rpc, inner);
      return defaultRequest(rpc);
    }
    if (method == 'desktop.answer') return true;
    return null;
  }

  void emit(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

Future<Map<Object?, Object?>> defaultRequest(String method) async {
  return switch (method) {
    'model.options' => {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'},
    'commands.catalog' => {'pairs': <Object?>[], 'categories': <Object?>[]},
    'config.get' => {'value': 'smart'},
    'approval.pending' => {'approvals': <Object?>[]},
    'session.list' => {'sessions': <Object?>[], 'scope': 'stored', 'next_cursor': null},
    'session.most_recent' => {'session_id': null},
    'session.create' => sessionSnapshot(),
    'prompt.submit' => {'status': 'started'},
    'session.interrupt' => {'status': 'resolved'},
    _ => <Object?, Object?>{},
  };
}

class TestController extends HermesChatController {
  TestController({required super.client});

  @override
  bool hasActiveSubagents = false;

  bool? stopRequestedOverride;
  HermesPendingPrompt? pendingPromptOverride;

  @override
  bool get stopRequested => stopRequestedOverride ?? super.stopRequested;

  @override
  HermesPendingPrompt? get pendingPrompt => pendingPromptOverride ?? super.pendingPrompt;

  void emit() => notifyListeners();
}

class ChatHarness {
  ChatHarness(this.runtime, this.controller, this.live, this.events);

  final FakeRuntime runtime;
  final TestController controller;
  final LiveBinding live;
  final DesktopEvents events;
}

class DesktopEvents {
  DesktopEvents(this.runtime);
  final FakeRuntime runtime;
  int version = 1;

  void changed({Map<String, Object?> patch = const {}, List<Object?>? messages, int messageStart = 0}) {
    runtime.emit({
      'type': 'bridge',
      'event': 'desktop.changed',
      'data': {
        'epoch': 'epoch-1',
        'profile': 'default',
        'session_id': 's1',
        'stored_session_id': 's1',
        'baseVersion': version,
        'version': version + 1,
        'patch': patch,
        'messageStart': ?(messages == null ? null : messageStart),
        'messageTail': ?messages,
      },
    });
    version++;
  }
}

Map<Object?, Object?> userMessage(String id, String text) => {
  'id': id,
  'role': 'user',
  'parts': [
    {'type': 'text', 'text': text},
  ],
};

Map<Object?, Object?> assistantMessage(
  String id, {
  String? text,
  String? reasoning,
  String? error,
  bool interrupted = false,
}) => {
  'id': id,
  'role': 'assistant',
  'error': ?error,
  if (interrupted) 'interrupted': true,
  'parts': [
    if (reasoning != null) {'type': 'reasoning', 'text': reasoning},
    if (text != null) {'type': 'text', 'text': text},
  ],
};

Future<ChatHarness> mountChat(WidgetTester tester, {Future<void> Function(TestController controller)? seed}) async {
  tester.view.physicalSize = const Size(1170, 2532);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);

  final runtime = FakeRuntime();
  final controller = TestController(client: runtime);
  final live = LiveBinding(controller, client: runtime);
  final events = DesktopEvents(runtime);
  addTearDown(() async {
    live.dispose();
    controller.dispose();
    await runtime.close();
  });
  await controller.initialize();
  await seed?.call(controller);
  await tester.pumpWidget(
    ProviderScope(
      child: MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        home: HermesChatPage(live: live),
      ),
    ),
  );
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 80));
  return ChatHarness(runtime, controller, live, events);
}

Future<void> pumpFrames(WidgetTester tester, double seconds) async {
  final frames = (seconds * 60).round();
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 16));
  }
}

Future<void> settleTurn(WidgetTester tester, {int milliseconds = 2500}) async {
  await tester.pump(Duration(milliseconds: milliseconds));
  await tester.pump(const Duration(milliseconds: 40));
}
