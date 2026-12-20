import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

class _FakeCall {
  _FakeCall(this.method, this.params);

  final String method;
  final Map<String, Object?> params;
}

class _FakeRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast(sync: true);
  final calls = <_FakeCall>[];
  Future<Map<Object?, Object?>> Function(String method, Map<String, Object?> params)? onGateway;

  HermesRuntimeStatus statusValue = const HermesRuntimeStatus(
    phase: HermesRuntimePhase.running,
    connection: 'connected',
    canonical: true,
  );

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
    calls.add(_FakeCall(method, safe));
    if (method == 'desktop.request') {
      final gatewayMethod = safe['method'] as String? ?? '';
      final gatewayParams = (safe['params'] as Map?)?.cast<String, Object?>() ?? const <String, Object?>{};
      final handler = onGateway;
      if (handler != null) return handler(gatewayMethod, gatewayParams);
      return _defaultGateway(gatewayMethod, gatewayParams);
    }
    return null;
  }

  List<Map<String, Object?>> gatewayParamsFor(String gatewayMethod) => [
    for (final call in calls)
      if (call.method == 'desktop.request' && call.params['method'] == gatewayMethod)
        (call.params['params'] as Map).cast<String, Object?>(),
  ];

  void emitEvent(Map<Object?, Object?> event) => _events.add(event);

  Future<void> close() => _events.close();
}

Future<Map<Object?, Object?>> _defaultGateway(String method, Map<String, Object?> params) async {
  switch (method) {
    case 'model.options':
      return {'providers': <Object?>[], 'model': 'm0', 'provider': 'auto'};
    case 'commands.catalog':
      return {'pairs': <Object?>[], 'categories': <Object?>[]};
    case 'config.get':
      if (params['key'] == 'approvals.mode') return {'value': 'smart'};
      return {'value': '0'};
    case 'approval.pending':
      return {'approvals': <Object?>[]};
    case 'session.list':
      return {'sessions': <Object?>[], 'scope': params['scope'] == 'live' ? 'live' : 'stored', 'next_cursor': null};
    case 'session.most_recent':
      return {'session_id': null};
    case 'session.create':
      return {
        'session_id': 's1',
        'revision': 0,
        'execution_generation': 0,
        'info': {'model': 'deepseek/deepseek-chat', 'provider': 'auto', 'approval_mode': 'smart', 'yolo': false},
      };
    case 'prompt.submit':
      return {'status': 'streaming', 'revision': 1, 'execution_generation': 1};
    default:
      return <Object?, Object?>{};
  }
}

final _tinyPng = base64Decode(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
);

void main() {
  group('pending image picker state', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController({bool canonical = true}) async {
      client = _FakeRuntimeClient();
      if (!canonical) {
        client.statusValue = const HermesRuntimeStatus(
          phase: HermesRuntimePhase.running,
          connection: 'connected',
          canonical: false,
        );
      }
      controller = HermesChatController(client: client);
      await controller.initialize();
      await Future<void>.delayed(const Duration(milliseconds: 5));
      client.calls.clear();
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    test('validates format, size and count and normalizes the filename', () async {
      await setUpController();
      expect(controller.addPendingImage(name: r'C:\Pictures\my.photo.heic', bytes: _tinyPng), isNull);
      expect(controller.pendingImages, hasLength(1));
      expect(controller.pendingImages.single.name, 'my.photo.png');
      expect(controller.pendingImages.single.mime, 'image/png');

      expect(
        controller.addPendingImage(name: 'note.txt', bytes: Uint8List.fromList([1, 2, 3, 4])),
        contains('不支持的图片格式'),
      );
      expect(controller.addPendingImage(name: 'empty.png', bytes: Uint8List(0)), contains('图片为空'));
      expect(
        controller.addPendingImage(name: 'huge.png', bytes: Uint8List(HermesChatController.maxPendingImageBytes + 1)),
        contains('图片过大'),
      );
      expect(controller.pendingImages, hasLength(1));
    });

    test('caps pending images at maxPendingImages', () async {
      await setUpController();
      for (var i = 0; i < HermesChatController.maxPendingImages; i++) {
        expect(controller.addPendingImage(name: 'p$i.png', bytes: _tinyPng), isNull);
      }
      expect(
        controller.addPendingImage(name: 'one-more.png', bytes: _tinyPng),
        contains('${HermesChatController.maxPendingImages}'),
      );
      expect(controller.pendingImages, hasLength(HermesChatController.maxPendingImages));
    });

    test('removes a pending image by id', () async {
      await setUpController();
      controller.addPendingImage(name: 'a.png', bytes: _tinyPng);
      controller.addPendingImage(name: 'b.png', bytes: _tinyPng);
      final firstId = controller.pendingImages.first.id;
      controller.removePendingImage(firstId);
      expect(controller.pendingImages.map((image) => image.name), ['b.png']);
    });
  });

  group('send with images', () {
    late _FakeRuntimeClient client;
    late HermesChatController controller;

    Future<void> setUpController({bool canonical = true}) async {
      client = _FakeRuntimeClient();
      if (!canonical) {
        client.statusValue = const HermesRuntimeStatus(
          phase: HermesRuntimePhase.running,
          connection: 'connected',
          canonical: false,
        );
      }
      controller = HermesChatController(client: client);
      await controller.initialize();
      await Future<void>.delayed(const Duration(milliseconds: 5));
      client.calls.clear();
    }

    tearDown(() async {
      controller.dispose();
      await client.close();
    });

    void emitUserMessage(String text, List<String> paths) {
      client.emitEvent({
        'type': 'bridge',
        'event': 'desktop.changed',
        'data': {
          'epoch': 'epoch-1',
          'profile': 'default',
          'session_id': 's1',
          'stored_session_id': 's1',
          'baseVersion': 0,
          'version': 1,
          'patch': {
            'busy': true,
            'model': 'm0',
            'provider': 'auto',
            'revision': 1,
            'executionGeneration': 1,
            'title': '',
            'prompts': <Object?>[],
            'queue': <Object?>[],
          },
          'messageStart': 0,
          'messageTail': [
            {
              'id': 'u1',
              'role': 'user',
              'parts': [
                {'type': 'text', 'text': text},
              ],
              'attachmentRefs': paths,
            },
          ],
        },
      });
    }

    test('stages images and submits canonical attachments in order', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'image.attach_bytes') {
          return {
            'attached': true,
            'path': '/root/.hermes/cache/images/upload_1.png',
            'mime': 'image/png',
            'name': 'upload_1.png',
            'count': 1,
            'text': '[User attached image: upload_1.png]',
          };
        }
        if (method == 'prompt.submit') {
          emitUserMessage(params['text'] as String, ['/root/.hermes/cache/images/upload_1.png']);
          return {'status': 'started', 'admission_id': 'adm-1'};
        }
        return _defaultGateway(method, params);
      };
      controller.addPendingImage(name: 'photo.heic', bytes: _tinyPng);

      await controller.send('这张图里是什么？');

      final attach = client.gatewayParamsFor('image.attach_bytes').single;
      expect(attach['session_id'], 's1');
      expect(attach['filename'], 'photo.png');
      expect(base64Decode(attach['content_base64'] as String), _tinyPng);

      final submit = client.gatewayParamsFor('prompt.submit').single;
      expect(submit['session_id'], 's1');
      expect(submit['text'], '这张图里是什么？');
      expect(submit.containsKey('submission_id'), isFalse);
      expect(submit.containsKey('input_id'), isFalse);
      expect(submit['attachments'], [
        {'path': '/root/.hermes/cache/images/upload_1.png', 'mime': 'image/png'},
      ]);

      expect(controller.pendingImages, isEmpty);
      expect(controller.turnRunning, isTrue);
      expect(controller.sendingImages, isFalse);
      expect(controller.error, isNull);
      final bubble = controller.messages.single;
      expect(bubble.role, HermesChatRole.user);
      expect(bubble.text, '这张图里是什么？');
      expect(bubble.imageCount, 1);
      expect(bubble.imageRefs, ['/root/.hermes/cache/images/upload_1.png']);
    });

    test('image-only send uses a fallback prompt and records every attachment', () async {
      await setUpController();
      var next = 0;
      client.onGateway = (method, params) async {
        if (method == 'image.attach_bytes') {
          next++;
          return {
            'attached': true,
            'path': '/root/.hermes/cache/images/upload_$next.png',
            'mime': 'image/png',
            'name': 'upload_$next.png',
            'count': next,
          };
        }
        if (method == 'prompt.submit') {
          emitUserMessage(params['text'] as String, const [
            '/root/.hermes/cache/images/upload_1.png',
            '/root/.hermes/cache/images/upload_2.png',
          ]);
          return {'status': 'started', 'admission_id': 'adm-1'};
        }
        return _defaultGateway(method, params);
      };
      controller.addPendingImage(name: 'a.png', bytes: _tinyPng);
      controller.addPendingImage(name: 'b.png', bytes: _tinyPng);

      await controller.send('   ');

      expect(client.gatewayParamsFor('image.attach_bytes'), hasLength(2));
      final submit = client.gatewayParamsFor('prompt.submit').single;
      expect(submit['text'], '看看这张图片里有什么？');
      expect((submit['attachments'] as List), hasLength(2));
      expect(controller.pendingImages, isEmpty);
      final bubble = controller.messages.single;
      expect(bubble.text, '看看这张图片里有什么？');
      expect(bubble.imageCount, 2);
      expect(bubble.imageRefs, ['/root/.hermes/cache/images/upload_1.png', '/root/.hermes/cache/images/upload_2.png']);
    });

    test('legacy gateway queues images through image.attach_bytes without attachments', () async {
      await setUpController(canonical: false);
      client.onGateway = (method, params) async {
        if (method == 'image.attach_bytes') {
          return {
            'attached': true,
            'path': '/root/.hermes/image_cache/upload_1.png',
            'name': 'upload_1.png',
            'count': 1,
          };
        }
        return _defaultGateway(method, params);
      };
      controller.addPendingImage(name: 'a.png', bytes: _tinyPng);

      await controller.send('hello');

      expect(client.gatewayParamsFor('image.attach_bytes'), hasLength(1));
      final submit = client.gatewayParamsFor('prompt.submit').single;
      expect(submit['text'], 'hello');
      expect(submit.containsKey('attachments'), isFalse);
      expect(controller.pendingImages, isEmpty);
    });

    test('attachment refusal keeps the image pending and skips prompt.submit', () async {
      await setUpController();
      client.onGateway = (method, params) async {
        if (method == 'image.attach_bytes') {
          return {'attached': false, 'message': 'image too large'};
        }
        return _defaultGateway(method, params);
      };
      controller.addPendingImage(name: 'a.png', bytes: _tinyPng);

      await controller.send('hello');

      expect(client.gatewayParamsFor('prompt.submit'), isEmpty);
      expect(controller.turnRunning, isFalse);
      expect(controller.sendingImages, isFalse);
      expect(controller.error, contains('image too large'));
      expect(controller.pendingImages, hasLength(1));
      expect(controller.messages, isEmpty);
    });

    test('new conversation clears pending images', () async {
      await setUpController();
      controller.addPendingImage(name: 'a.png', bytes: _tinyPng);
      expect(controller.pendingImages, hasLength(1));

      await controller.runNewConversation();

      expect(controller.pendingImages, isEmpty);
    });
  });
}
