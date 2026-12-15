import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/live/live.dart';

typedef Json = Map<String, dynamic>;

Json fixture(String name) => jsonDecode(File('test/live/$name.json').readAsStringSync()) as Json;

void main() {
  final desktop = fixture('desktop');
  final gateway = fixture('gateway');
  final callData = desktop['calls'][0];
  final events = (gateway['events'] as List).map((e) => e['params'] as Json).toList();
  test('原版 GPT-Live 会话请求体与 SDP', () {
    final startup = gateway['startup'] as Json;
    expect(
      buildLiveSessionRequest(sdp: startup['sdp'] as String, history: (startup['history'] as List).cast<Json>()),
      startup['output'],
    );
  });

  for (final mode in ['正常', '事件抢先于回执', '提交期间挂断']) {
    test('原版 Gateway 回放：$mode', () async {
      expect(gateway['commit'], desktop['commit']);
      final receipt = Completer<Json>();
      final actual = <Json>[];
      final call = LiveConversation(
        sessionId: 'chat',
        nextSubmissionId: () => 's',
        send: actual.add,
        request: (method, params) {
          expect(method, 'prompt.submit');
          actual.add(params);
          return receipt.future;
        },
      );
      addTearDown(call.dispose);
      final inputs = (callData['inputs'] as List).cast<Json>().where((e) => e.containsKey('type')).toList();
      for (final input in inputs.take(inputs.length - 1)) {
        await call.onLiveEvent(input);
      }
      final submitted = call.onLiveEvent(inputs.last);
      await Future<void>.delayed(Duration.zero);
      expect(actual, [callData['outputs'][0]]);
      if (mode == '正常') {
        receipt.complete(gateway['receipt'] as Json);
        await submitted;
      } else if (mode == '提交期间挂断') {
        call.close();
      }
      for (final event in events) {
        call.onGatewayEvent({...event, 'session_id': 'other'});
        call.onGatewayEvent({...event, 'admission_id': 'other'});
        call.onGatewayEvent(event);
      }
      if (!receipt.isCompleted) receipt.complete(gateway['receipt'] as Json);
      await submitted;
      call.onGatewayEvent(events.last);
      if (mode == '提交期间挂断') {
        expect(actual, [
          callData['outputs'][0],
          {'type': 'session.close'},
        ]);
      } else {
        expect(actual, callData['outputs']);
      }
    });
  }
}
