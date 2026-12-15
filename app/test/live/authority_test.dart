// Gateway Session Authority 黑盒回归：通过公开入口验证带印记事件的 epoch 隔离。
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

Json _frame(String type, Json payload, Object? epoch, Object? generation) {
  final frame = <String, dynamic>{'type': type, 'session_id': 'chat', 'admission_id': 'a', 'payload': payload};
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

  test('仅 payload 带倒退 generation 的 session.info idle 不得结束当前轮', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    expect(call.busy, isTrue);

    // 顶层无印记，仅 payload 携带比当前轮更旧的 generation。
    call.onGatewayEvent(
      _frame('session.info', <String, dynamic>{'running': false, 'execution_generation': 0}, null, null),
    );
    expect(call.busy, isTrue, reason: 'generation 倒退的 idle 快照不得结束当前轮');

    // 同 epoch、generation 不倒退的 idle 仍可正常结束当前轮。
    call.onGatewayEvent(
      _frame('session.info', <String, dynamic>{'running': false, 'execution_generation': 1}, null, null),
    );
    expect(call.busy, isFalse);
  });

  test('带 epoch 键但无 generation 的 admission-only 帧不得结束当前轮', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    expect(call.busy, isTrue);

    call.onGatewayEvent(<String, dynamic>{
      'type': 'session.info',
      'session_id': 'chat',
      'admission_id': 'a',
      'authority_epoch': null,
      'payload': <String, dynamic>{'running': false, 'execution_generation': 1},
    });
    expect(call.busy, isTrue, reason: '无 generation 的 admission-only 帧不是生命周期帧');
  });

  test('无印记的输出帧不应被 authority fence 丢弃', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    // 上游 execution-authority.ts:87-88：无印记的非生命周期帧直接放行。
    call.onGatewayEvent(_frame('message.delta', <String, dynamic>{'text': 'Hello '}, null, null));
    expect(call.pendingResponseText, 'Hello ');
  });

  test('queued 回执后由带印记 message.start 建立印记并隔离旧 epoch 输出', () async {
    final sent = <Json>[];
    final call = LiveConversation(
      sessionId: 'chat',
      nextSubmissionId: () => 's',
      send: sent.add,
      // queued 回执没有 epoch/generation，不能从回执建立印记。
      request: (method, params) async => <String, dynamic>{'admission_id': 'a', 'status': 'queued'},
    );
    addTearDown(call.dispose);
    await call.onLiveEvent(<String, dynamic>{
      'type': 'session.delegation.created',
      'delegation': <String, dynamic>{'id': 'd'},
    });

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    call.onGatewayEvent(_frame('message.delta', <String, dynamic>{'text': 'STALE'}, 1, 1));
    expect(call.pendingResponseText, isEmpty, reason: '旧 epoch 的输出帧必须被新建立的印记拒绝');
    call.onGatewayEvent(_frame('message.delta', <String, dynamic>{'text': 'FRESH'}, 2, 1));
    expect(call.pendingResponseText, 'FRESH');
  });

  test('更新 epoch/generation 后重置 terminal，后续输出帧可跟随', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    call.onGatewayEvent(_frame('message.error', <String, dynamic>{'message': 'boom'}, 2, 1));
    // 新 epoch/generation 的启动帧应重置上一 execution 的 terminal。
    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 3, 2));
    call.onGatewayEvent(_frame('message.delta', <String, dynamic>{'text': 'Fresh'}, 3, 2));
    expect(call.pendingResponseText, 'Fresh');
  });

  test('无 epoch 的旧 generation 完成帧不得结束当前轮', () async {
    final sent = <Json>[];
    final call = await _openCall(sent);
    addTearDown(call.dispose);

    call.onGatewayEvent(_frame('message.start', <String, dynamic>{}, 2, 1));
    call.onGatewayEvent(_frame('message.complete', <String, dynamic>{'text': 'OLD'}, null, 0));
    expect(call.busy, isTrue);
    expect(call.pendingResponseText, isEmpty);
  });
}
