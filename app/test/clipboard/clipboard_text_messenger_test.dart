import 'package:hermes_go/clipboard/clipboard_text_messenger.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

class _Inner implements BinaryMessenger {
  final sent = <(String, ByteData?)>[];
  final handlers = <String>[];

  @override
  Future<ByteData?>? send(String channel, ByteData? message) {
    sent.add((channel, message));
    return Future.value();
  }

  @override
  Future<void> handlePlatformMessage(String channel, ByteData? data, PlatformMessageResponseCallback? callback) async {}

  @override
  void setMessageHandler(String channel, MessageHandler? handler) => handlers.add(channel);
}

class _Answer implements BinaryMessenger {
  _Answer(this.reply);
  final ByteData reply;

  @override
  Future<ByteData?>? send(String channel, ByteData? message) => Future.value(reply);

  @override
  Future<void> handlePlatformMessage(String channel, ByteData? data, PlatformMessageResponseCallback? callback) async {}

  @override
  void setMessageHandler(String channel, MessageHandler? handler) {}
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const codec = JSONMethodCodec();
  const platform = 'flutter/platform';
  ByteData call(String method, [Object? args]) => codec.encodeMethodCall(MethodCall(method, args));
  Future<Object?> answer(Future<ByteData?>? reply) async => codec.decodeEnvelope((await reply)!);

  group('Android', () {
    ClipboardTextMessenger answering(Object? text) =>
        ClipboardTextMessenger(_Answer(codec.encodeSuccessEnvelope(text == null ? null : {'text': text})));

    test('a copied picture read as its bytes pastes nothing (#1684)', () async {
      final messenger = answering('\u00ff\u00d8\u00ff\u00e1\u0000\u0010Exif\u0000\u0000MM');
      expect(await answer(messenger.send(platform, call('Clipboard.getData', 'text/plain'))), isNull);
    });

    test('text, emoji and an odd replacement character paste as they are', () async {
      const text = '中文 😀 a\ufffdb\n  ';
      final messenger = answering(text);
      expect(await answer(messenger.send(platform, call('Clipboard.getData', 'text/plain'))), {'text': text});
    });

    test('other messages pass through untouched', () async {
      final inner = _Inner();
      final messenger = ClipboardTextMessenger(inner);
      await messenger.send(platform, call('Clipboard.setData', {'text': 'x'}));
      expect(inner.sent, hasLength(1));
    });
  });
}
