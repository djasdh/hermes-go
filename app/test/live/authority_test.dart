// Gateway Session Authority 黑盒回归：通过公开入口验证带印记事件的 epoch 隔离。
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

Json _frame(String type, Json payload, Object? epoch, Object? generation) {
  final frame = <String, dynamic>{
    'type': type,
    'session_id': 'chat',
    'admission_id': 'a',
    'payload': payload,
  };
  if (epoch != null) {
    frame['authority_epoch'] = epoch;
  }
  if (generation != null) {
    frame['execution_generation'] = generation;
  }
  return frame;
}

Future<LiveConversation> _openCall(List<Json> sent) async {
  final call = LiveConversation(
    sessionId: 'chat',
    nextSubmissionId: () => 's',
    send: sent.add,
    request: (method, params) async {
      expect(method, 'prompt.submit');
      expect(params['surface'], 'voice-live');
      return <String, dynamic>{
        'admission_id': 'a',
        'status': 'started',
        'authority_epoch': 2,
        'execution_generation': 1,
      };
    },
  );
  await call.onLiveEvent(<String, dynamic>{
    'type': 'session.delegation.created',
    'delegation': <String, dynamic>{'id': 'd'},
  });
  return call;
}

void main() {
  test('旧 authority epoch 的 message.complete 不得结束当前轮', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    expect(call.busy, isTrue);

    // 同 admission、同 generation，但属于已退役 epoch 的完成帧。
    call.onGatewayEvent(_frame('message.complete', <String, dynamic>{'text': 'STALE'}, 1, 1));
    expect(call.busy, isTrue, reason: '旧 epoch 的完成帧必须被 authority fence 拒绝');

    // 当前 epoch 的正常完成帧才允许结束并朗读。
    call.onGatewayEvent(_frame('message.complete', <String, dynamic>{'text': 'Correct answer.'}, 2, 1));
    final spoken = sent
        .where((event) => event['type'] == 'session.commentary.append')
        .map((event) => event['content'] as String)
        .join();
    expect(spoken, 'Correct answer.');
    expect(spoken, isNot(contains('STALE')));
  });
}
