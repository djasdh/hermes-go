import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_chat_controller.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';
import 'package:hermes_go/ui/hermes/hermes_pending_images.dart';

class _QuietRuntimeClient extends HermesRuntimeClient {
  final _events = StreamController<Map<Object?, Object?>>.broadcast();

  @override
  Stream<Map<Object?, Object?>> get events => _events.stream;

  @override
  Future<HermesRuntimeStatus> status() async => const HermesRuntimeStatus();

  @override
  Future<Map<String, Object?>> connectionConfig() async => const {'mode': 'local'};

  @override
  Future<void> saveConnectionConfig(Map<String, Object?> config) async {}

  Future<void> close() => _events.close();
}

final _tinyPng = base64Decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=');

void main() {
  testWidgets('renders picked thumbnails and removes one on close tap', (tester) async {
    final client = _QuietRuntimeClient();
    final controller = HermesChatController(client: client);
    addTearDown(() async {
      controller.dispose();
      await client.close();
    });
    controller.addPendingImage(name: 'first.png', bytes: _tinyPng);
    controller.addPendingImage(name: 'second.png', bytes: _tinyPng);

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AnimatedBuilder(
            animation: controller,
            builder: (context, _) => HermesPendingImagesStrip(controller: controller),
          ),
        ),
      ),
    );

    expect(find.text('待发送图片 · 2/${HermesChatController.maxPendingImages}'), findsOneWidget);
    expect(find.byType(Image), findsNWidgets(2));
    expect(find.byKey(const ValueKey<String>('pending-image-img-1')), findsOneWidget);

    await tester.tap(find.byIcon(Icons.close).first);
    await tester.pump();

    expect(controller.pendingImages.map((image) => image.name), ['second.png']);
    expect(find.text('待发送图片 · 1/${HermesChatController.maxPendingImages}'), findsOneWidget);
    expect(find.byType(Image), findsOneWidget);
  });
}
