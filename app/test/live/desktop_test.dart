import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

void main() {
  final evidence = jsonDecode(File('test/live/desktop.json').readAsStringSync()) as Json;
  for (final (index, row) in (evidence['history'] as List).indexed) {
    test('Desktop 初始上下文 $index', () {
      expect(toLiveHistory((row['input'] as List).cast<Json>()), row['output']);
    });
  }
  for (final (index, row) in (evidence['chunks'] as List).indexed) {
    test('Desktop 朗读分块 $index', () {
      expect(chunkForCommentary(row['input'] as String), row['output']);
    });
  }
  for (final (index, row) in (evidence['calls'] as List).indexed) {
    test('Desktop 通话完整输出序列 $index', () async {
      final actual = <Json>[];
      final call = LiveConversation(
        sessionId: 'chat',
        nextSubmissionId: () => 's',
        send: actual.add,
        request: (method, params) async {
          expect(method, 'prompt.submit');
          actual.add(params);
          return {'admission_id': 'a', 'status': 'started', 'execution_generation': 1};
        },
      );
      addTearDown(call.dispose);
      void gateway(String type, [Json payload = const {}]) => call.onGatewayEvent({
        'type': type,
        'session_id': 'chat',
        'admission_id': 'a',
        'execution_generation': 1,
        'payload': payload,
      });
      var streamed = '';
      for (final input in (row['inputs'] as List).cast<Json>()) {
        if (input.containsKey('type')) {
          await call.onLiveEvent(input);
        } else if (input.containsKey('muted')) {
          call.setMuted(input['muted'] as bool);
        } else if (input['stopTurn'] == true) {
          call.stopTurn();
        } else if (input['tool'] != null) {
          gateway('tool.start', {'tool_name': input['tool'], 'tool_call_id': 't'});
        } else if (input['response']?['pending'] == true) {
          final text = input['response']['text'] as String;
          gateway('message.delta', {'text': text.substring(streamed.length)});
          streamed = text;
        } else if (input['busy'] == true) {
          gateway('message.start');
        } else {
          gateway('message.complete', {'text': input['response']?['text'] ?? ''});
        }
      }
      expect(actual, row['outputs']);
    });
  }
}
