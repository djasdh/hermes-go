import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

/// 只通过公开入口 [LiveConversation.onGatewayEvent] / [onLiveEvent] 回放，
/// 不调用内部实现；可观测输出为 `send` 收到的 commentary 文本。
void main() {
  final evidence = jsonDecode(File('test/live/segment_identity.json').readAsStringSync()) as Json;
  for (final row in (evidence['cases'] as List).cast<Json>()) {
    test('原版 segment-identity 回放：${row['name']}', () async {
      final sent = <Json>[];
      final call = LiveConversation(
        sessionId: 'chat',
        nextSubmissionId: () => 's',
        send: sent.add,
        request: (method, params) async {
          expect(method, 'prompt.submit');
          return <String, dynamic>{
            'admission_id': 'a',
            'status': 'started',
            'execution_generation': 1,
          };
        },
      );
      addTearDown(call.dispose);

      await call.onLiveEvent(<String, dynamic>{
        'type': 'session.delegation.created',
        'delegation': <String, dynamic>{'id': 'seg'},
      });
      await Future<void>.delayed(Duration.zero);

      void gateway(String type, Json payload) => call.onGatewayEvent(<String, dynamic>{
        'type': type,
        'session_id': 'chat',
        'admission_id': 'a',
        'execution_generation': 1,
        'payload': payload,
      });
      final pendingTexts = (row['pendingTexts'] as List).cast<String>();
      for (final (index, op) in (row['ops'] as List).cast<Json>().indexed) {
        if (op['kind'] == 'delta') {
          final payload = <String, dynamic>{'text': op['text']};
          if (op['turn_id'] != null) {
            payload['turn_id'] = op['turn_id'];
            payload['segment'] = op['segment'];
            if (op['offset'] != null) payload['offset'] = op['offset'];
          }
          gateway('message.delta', payload);
        } else {
          gateway('message.interim', <String, dynamic>{
            'text': op['text'],
            'turn_id': op['turn_id'],
            'segment': op['segment'],
            'already_streamed': op['already_streamed'],
          });
        }
        // 终稿可能掩盖流式重复，complete 前先核对累积回复文本。
        expect(call.pendingResponseText, pendingTexts[index],
            reason: '${row['name']} 第 ${index + 1} 步的 pendingResponseText');
      }
      gateway('message.complete', <String, dynamic>{'text': row['finalText']});

      final chunks = sent
          .where((event) => event['type'] == 'session.commentary.append')
          .map((event) => event['content'] as String)
          .toList();
      expect(chunks, row['commentary']);
    });
  }
}
