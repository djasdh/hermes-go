import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

Json delegate(String id) => <String, dynamic>{
  'type': 'session.delegation.created',
  'delegation': <String, dynamic>{'id': id},
};

void main() {
  test('等待回执期间的新委托不向已结束 generation 发送 interrupt', () async {
    final requests = <Json>[];
    var submission = 0;
    final stalled = Completer<Json>();
    final call = LiveConversation(
      sessionId: 'chat',
      nextSubmissionId: () => 's${++submission}',
      send: (_) {},
      request: (method, params) async {
        requests.add(<String, dynamic>{'method': method, ...params});
        if (method == 'prompt.submit' && params['submission_id'] == 's2') {
          return stalled.future;
        }
        return <String, dynamic>{
          'admission_id': 'a',
          'status': 'started',
          'execution_generation': 1,
        };
      },
    );
    addTearDown(call.dispose);

    void gateway(String type, Json payload) => call.onGatewayEvent(<String, dynamic>{
      'type': type,
      'session_id': 'chat',
      'admission_id': 'a',
      'execution_generation': 1,
      'payload': payload,
    });

    // 旧 generation 1 已真正结束。
    unawaited(call.onLiveEvent(delegate('d1')));
    await Future<void>.delayed(Duration.zero);
    gateway('message.complete', <String, dynamic>{'text': 'done'});
    await Future<void>.delayed(Duration.zero);
    expect(call.busy, isFalse);
    expect(requests.where((r) => r['method'] == 'session.interrupt'), isEmpty);

    // 下一轮已提交但仍在等回执，此时又来一个委托。
    unawaited(call.onLiveEvent(delegate('d2')));
    await Future<void>.delayed(Duration.zero);
    unawaited(call.onLiveEvent(delegate('d3')));
    await Future<void>.delayed(Duration.zero);

    expect(
      requests.where((r) => r['method'] == 'session.interrupt').toList(),
      isEmpty,
      reason: '旧 generation 1 已结束，d2 未获 admission，不应向任何任务发 interrupt',
    );
    stalled.complete(<String, dynamic>{'admission_id': 'a', 'status': 'started'});
    await Future<void>.delayed(Duration.zero);
  });

  test('繁忙轮次被新委托抢占仍发送 interrupt', () async {
    final requests = <Json>[];
    var submission = 0;
    final call = LiveConversation(
      sessionId: 'chat',
      nextSubmissionId: () => 's${++submission}',
      send: (_) {},
      request: (method, params) async {
        requests.add(<String, dynamic>{'method': method, ...params});
        return <String, dynamic>{
          'admission_id': 'a',
          'status': 'started',
          'execution_generation': 3,
        };
      },
    );
    addTearDown(call.dispose);

    unawaited(call.onLiveEvent(delegate('b1')));
    await Future<void>.delayed(Duration.zero);
    expect(call.busy, isTrue);
    unawaited(call.onLiveEvent(delegate('b2')));
    await Future<void>.delayed(Duration.zero);

    final interrupts = requests.where((r) => r['method'] == 'session.interrupt').toList();
    expect(interrupts, hasLength(1));
    expect(interrupts.single['execution_generation'], 3);
  });
}
