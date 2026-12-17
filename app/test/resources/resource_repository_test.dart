import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/resources/resource_models.dart';
import 'package:hermes_go/resources/resource_repository.dart';

const _shaEmpty = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';
const _shaAbc = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad';
const _shaLong = '248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1';

DateTime _t(int minute, {int second = 0}) => DateTime.utc(2026, 1, 1, 12, minute, second);

ResourceConversation _conversation(
  String sessionId, {
  String? title,
  required DateTime updatedAt,
  required List<ResourceMessage> messages,
  DateTime? createdAt,
  bool pinned = false,
  bool remoteDeleted = false,
  String? model,
}) => ResourceConversation(
  sessionId: sessionId,
  title: title ?? 'Title $sessionId',
  createdAt: createdAt ?? updatedAt,
  updatedAt: updatedAt,
  messages: messages,
  model: model,
  pinned: pinned,
  remoteDeleted: remoteDeleted,
);

void main() {
  late Directory tempDir;

  setUp(() {
    tempDir = Directory.systemTemp.createTempSync('hermes_resources_test_');
  });

  tearDown(() {
    if (tempDir.existsSync()) tempDir.deleteSync(recursive: true);
  });

  group('models', () {
    test('ResourceMessage json round-trip stores UTC ISO8601 and copyWith works', () {
      final message = ResourceMessage(
        id: 'm1',
        role: 'assistant',
        text: 'hello',
        createdAt: DateTime.utc(2026, 2, 3, 4, 5, 6, 7),
        label: 'final',
      );
      final json = message.toJson();
      expect(json['createdAt'], '2026-02-03T04:05:06.007Z');
      final restored = ResourceMessage.fromJson(json);
      expect(restored.id, 'm1');
      expect(restored.role, 'assistant');
      expect(restored.text, 'hello');
      expect(restored.createdAt, message.createdAt);
      expect(restored.createdAt.isUtc, isTrue);
      expect(restored.label, 'final');

      final copy = message.copyWith(text: 'changed');
      expect(copy.text, 'changed');
      expect(copy.id, 'm1');
      expect(copy.label, 'final');
    });

    test('ResourceConversation json round-trip and preview/messageCount', () {
      final conversation = ResourceConversation(
        sessionId: 's-1',
        title: 'Session',
        createdAt: _t(1),
        updatedAt: _t(2),
        messages: [
          ResourceMessage(id: '1', role: 'user', text: 'first', createdAt: _t(1)),
          ResourceMessage(id: '2', role: 'assistant', text: 'second', createdAt: _t(1, second: 1)),
        ],
        model: 'model-x',
        pinned: true,
        remoteDeleted: true,
      );
      expect(conversation.messageCount, 2);
      expect(conversation.preview, 'second');

      final json = conversation.toJson();
      expect(json['createdAt'], '2026-01-01T12:01:00.000Z');
      final restored = ResourceConversation.fromJson(json);
      expect(restored.sessionId, 's-1');
      expect(restored.title, 'Session');
      expect(restored.createdAt, _t(1));
      expect(restored.updatedAt, _t(2));
      expect(restored.model, 'model-x');
      expect(restored.pinned, isTrue);
      expect(restored.remoteDeleted, isTrue);
      expect(restored.messages.map((m) => m.text), ['first', 'second']);

      final copy = conversation.copyWith(title: 'New', pinned: false);
      expect(copy.sessionId, 's-1');
      expect(copy.title, 'New');
      expect(copy.pinned, isFalse);
      expect(copy.messages, conversation.messages);
    });

    test('preview skips trailing empty messages and truncates at ~80 characters', () {
      final long = List.filled(100, '字').join();
      final conversation = _conversation(
        's-preview',
        updatedAt: _t(1),
        messages: [
          ResourceMessage(id: '1', role: 'user', text: long, createdAt: _t(1)),
          ResourceMessage(id: '2', role: 'assistant', text: '   \n ', createdAt: _t(1)),
        ],
      );
      expect(conversation.preview.runes.length, 80);
      expect(conversation.preview, long.substring(0, 80));

      final empty = _conversation(
        's-empty',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: '', createdAt: _epoch)],
      );
      expect(empty.preview, '');
    });

    test('ResourceFile json round-trip uses supplied localPath and isImage', () {
      final file = ResourceFile(
        id: 'file_1',
        name: 'photo.png',
        mime: 'image/png',
        size: 3,
        sha256: _shaAbc,
        createdAt: _t(5),
        localPath: r'C:\tmp\photo.png',
        sessionId: 's-1',
        remotePath: '/remote/photo.png',
        messageId: 'm-1',
        status: 'sent',
      );
      expect(file.isImage, isTrue);
      final json = file.toJson();
      final restored = ResourceFile.fromJson(json, localPath: '/other/local/photo.png');
      expect(restored.localPath, '/other/local/photo.png');
      expect(restored.id, 'file_1');
      expect(restored.name, 'photo.png');
      expect(restored.mime, 'image/png');
      expect(restored.size, 3);
      expect(restored.sha256, _shaAbc);
      expect(restored.createdAt, _t(5));
      expect(restored.sessionId, 's-1');
      expect(restored.remotePath, '/remote/photo.png');
      expect(restored.messageId, 'm-1');
      expect(restored.status, 'sent');

      final text = ResourceFile(
        id: 'f2',
        name: 'a.txt',
        mime: 'text/plain',
        size: 0,
        sha256: _shaEmpty,
        createdAt: _epoch,
        localPath: '/tmp/a.txt',
      );
      expect(text.isImage, isFalse);
      expect(text.status, 'local');
      final updated = text.copyWith(status: 'failed', name: 'b.txt');
      expect(updated.status, 'failed');
      expect(updated.name, 'b.txt');
      expect(updated.id, 'f2');
    });
  });

  group('repository files', () {
    test('open on empty directory creates layout and yields empty lists', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      expect(repo.root.path, tempDir.path);
      expect(repo.conversations, isEmpty);
      expect(repo.files, isEmpty);
      expect(Directory('${tempDir.path}${Platform.pathSeparator}conversations').existsSync(), isTrue);
      expect(Directory('${tempDir.path}${Platform.pathSeparator}files').existsSync(), isTrue);
    });

    test('addFile writes bytes, computes sha256, records metadata and supports search', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      var notifications = 0;
      repo.addListener(() => notifications++);

      final abc = await repo.addFile(name: 'abc.txt', mime: 'text/plain', bytes: utf8.encode('abc'));
      expect(abc.status, 'local');
      expect(abc.name, 'abc.txt');
      expect(abc.mime, 'text/plain');
      expect(abc.size, 3);
      expect(abc.sha256, _shaAbc);
      expect(abc.isImage, isFalse);
      expect(abc.createdAt.isUtc, isTrue);
      expect(abc.localPath, contains('files'));
      expect(File(abc.localPath).existsSync(), isTrue);
      expect(File(abc.localPath).readAsStringSync(), 'abc');
      expect(abc.localPath, endsWith('abc.txt'));
      expect(abc.localPath, contains(abc.id));
      expect(notifications, 1);

      final longBytes = utf8.encode('abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq');
      final longFile = await repo.addFile(name: 'long.bin', mime: 'application/octet-stream', bytes: longBytes);
      expect(longFile.sha256, _shaLong);
      expect(longFile.size, longBytes.length);
      expect(longFile.id, isNot(abc.id));

      final empty = await repo.addFile(name: 'empty', mime: 'image/png', bytes: const [], sessionId: 's-42');
      expect(empty.sha256, _shaEmpty);
      expect(empty.size, 0);
      expect(empty.isImage, isTrue);
      expect(empty.sessionId, 's-42');

      final unsafe = await repo.addFile(name: '../evil:name?.png', mime: 'image/png', bytes: [1, 2, 3]);
      final unsafeFile = File(unsafe.localPath);
      expect(unsafeFile.existsSync(), isTrue);
      expect(unsafeFile.parent.path, Directory('${tempDir.path}${Platform.pathSeparator}files').path);
      expect(unsafe.name, '../evil:name?.png');
      expect(unsafe.localPath.contains('..'), isFalse);

      expect(repo.files.length, 4);
      expect(repo.fileById(abc.id)?.sha256, _shaAbc);
      expect(repo.fileById('missing'), isNull);

      expect(repo.searchFiles('ABC').map((f) => f.id), [abc.id]);
      expect(repo.searchFiles('image/').map((f) => f.id), containsAll([empty.id, unsafe.id]));
      expect(repo.searchFiles('s-42').map((f) => f.id), [empty.id]);
      expect(repo.searchFiles('long.bin').map((f) => f.id), [longFile.id]);
      expect(repo.searchFiles('no-such-match'), isEmpty);
      expect(repo.searchFiles('').length, 4);

      // 重新打开同一目录，元数据仍可恢复。
      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.files.length, 4);
      final restoredAbc = reopened.fileById(abc.id)!;
      expect(restoredAbc.localPath, abc.localPath);
      expect(restoredAbc.sha256, _shaAbc);
      expect(restoredAbc.size, 3);
      expect(restoredAbc.createdAt, abc.createdAt);
    });

    test('markFileSent and markFileFailed persist across reopen', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final sent = await repo.addFile(name: 'a.png', mime: 'image/png', bytes: [1, 2, 3]);
      final failed = await repo.addFile(name: 'b.png', mime: 'image/png', bytes: [4, 5]);
      var notifications = 0;
      repo.addListener(() => notifications++);

      await repo.markFileSent(sent.id, remotePath: '/remote/a.png', sessionId: 's-9', messageId: 'm-9');
      await repo.markFileFailed(failed.id);
      expect(notifications, 2);
      expect(repo.fileById(sent.id)!.status, 'sent');
      expect(repo.fileById(sent.id)!.remotePath, '/remote/a.png');
      expect(repo.fileById(sent.id)!.sessionId, 's-9');
      expect(repo.fileById(sent.id)!.messageId, 'm-9');
      expect(repo.fileById(failed.id)!.status, 'failed');

      final reopened = await ResourceRepository.open(directory: tempDir);
      final restoredSent = reopened.fileById(sent.id)!;
      expect(restoredSent.status, 'sent');
      expect(restoredSent.remotePath, '/remote/a.png');
      expect(restoredSent.sessionId, 's-9');
      expect(restoredSent.messageId, 'm-9');
      expect(restoredSent.localPath, sent.localPath);
      expect(reopened.fileById(failed.id)!.status, 'failed');

      // 未知 id 静默忽略。
      await reopened.markFileFailed('missing');
      await reopened.markFileSent('missing', remotePath: '/x');
      expect(reopened.files.length, 2);
    });

    test('deleteFile removes local copy and record, persisted after reopen', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final keep = await repo.addFile(name: 'keep.txt', mime: 'text/plain', bytes: [1]);
      final drop = await repo.addFile(name: 'drop.txt', mime: 'text/plain', bytes: [2]);
      expect(File(drop.localPath).existsSync(), isTrue);

      expect(await repo.deleteFile(drop.id), isTrue);
      expect(await repo.deleteFile(drop.id), isFalse);
      expect(await repo.deleteFile('missing'), isFalse);
      expect(File(drop.localPath).existsSync(), isFalse);
      expect(File(keep.localPath).existsSync(), isTrue);
      expect(repo.files.map((f) => f.id), [keep.id]);

      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.files.map((f) => f.id), [keep.id]);
      expect(reopened.fileById(drop.id), isNull);
    });
  });

  group('repository conversations', () {
    test('saveConversation creates, overwrites and sorts pinned first then updatedAt desc', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      var notifications = 0;
      repo.addListener(() => notifications++);

      final older = _conversation(
        's-older',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: 'm1', role: 'user', text: 'hi', createdAt: _t(1))],
      );
      final newer = _conversation(
        's-newer',
        updatedAt: _t(5),
        messages: [
          ResourceMessage(id: 'm2', role: 'user', text: 'question about FLUTTER', createdAt: _t(5)),
          ResourceMessage(id: 'm3', role: 'assistant', text: 'answer', createdAt: _t(5)),
        ],
      );
      final pinnedOld = _conversation(
        's/pinned:weird/../id',
        title: 'Pinned',
        updatedAt: _t(2),
        pinned: true,
        messages: [ResourceMessage(id: 'm4', role: 'assistant', text: 'pinned text', createdAt: _t(2))],
      );

      await repo.saveConversation(older);
      await repo.saveConversation(newer);
      await repo.saveConversation(pinnedOld);
      expect(notifications, 3);

      expect(repo.conversations.map((c) => c.sessionId), [pinnedOld.sessionId, newer.sessionId, older.sessionId]);
      final loadedNewer = repo.conversationById(newer.sessionId)!;
      expect(loadedNewer.messageCount, 2);
      expect(loadedNewer.preview, 'answer');
      expect(loadedNewer.messages.first.text, 'question about FLUTTER');

      // 会话文件落在 conversations/ 下，不含路径穿越。
      final conversationFiles = Directory(
        '${tempDir.path}${Platform.pathSeparator}conversations',
      ).listSync().whereType<File>().toList();
      expect(conversationFiles.length, 3);
      for (final file in conversationFiles) {
        expect(file.parent.path, Directory('${tempDir.path}${Platform.pathSeparator}conversations').path);
      }
      expect(pinnedOld.sessionId, contains('..'));

      // 同名覆盖更新：仍只有 3 条会话，内容与排序更新。
      final updatedOlder = older.copyWith(
        title: 'Updated older',
        updatedAt: _t(10),
        messages: [
          ResourceMessage(id: 'm1', role: 'user', text: 'hi', createdAt: _t(1)),
          ResourceMessage(id: 'm5', role: 'assistant', text: 'final answer', createdAt: _t(10)),
          ResourceMessage(id: 'm6', role: 'notice', text: '   ', createdAt: _t(10)),
        ],
      );
      await repo.saveConversation(updatedOlder);
      expect(repo.conversations.map((c) => c.sessionId), [pinnedOld.sessionId, older.sessionId, newer.sessionId]);
      expect(repo.conversationById(older.sessionId)!.title, 'Updated older');
      expect(repo.conversationById(older.sessionId)!.messageCount, 3);
      expect(repo.conversationById(older.sessionId)!.preview, 'final answer');
      expect(Directory('${tempDir.path}${Platform.pathSeparator}conversations').listSync().whereType<File>().length, 3);

      // index.json 含版本号、会话元数据与文件元数据。
      final index =
          jsonDecode(File('${tempDir.path}${Platform.pathSeparator}index.json').readAsStringSync())
              as Map<String, dynamic>;
      expect(index['version'], 1);
      expect((index['conversations'] as List).length, 3);
      expect((index['files'] as List), isEmpty);

      // 重新打开后排序、内容、模型/标志保持。
      final modelConv = _conversation(
        's-model',
        updatedAt: _t(3),
        model: 'deepseek',
        remoteDeleted: true,
        messages: const [],
      );
      await repo.saveConversation(modelConv);
      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.conversations.map((c) => c.sessionId), [
        pinnedOld.sessionId,
        older.sessionId,
        newer.sessionId,
        modelConv.sessionId,
      ]);
      expect(reopened.conversationById(pinnedOld.sessionId)!.pinned, isTrue);
      expect(reopened.conversationById(modelConv.sessionId)!.model, 'deepseek');
      expect(reopened.conversationById(modelConv.sessionId)!.remoteDeleted, isTrue);
      expect(reopened.conversationById(older.sessionId)!.updatedAt, _t(10));
    });

    test('searchConversations matches title or any message text case-insensitively', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final byTitle = _conversation(
        's-title',
        title: 'Flutter Layout Notes',
        updatedAt: _t(2),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'hello', createdAt: _t(2))],
      );
      final byMessage = _conversation(
        's-message',
        title: 'Other',
        updatedAt: _t(1),
        messages: [
          ResourceMessage(id: '2', role: 'user', text: 'plain', createdAt: _t(1)),
          ResourceMessage(id: '3', role: 'assistant', text: 'Use FLUTTER widgets', createdAt: _t(1)),
        ],
      );
      final none = _conversation('s-none', title: 'Nothing', updatedAt: _t(3), messages: const []);
      await repo.saveConversation(byTitle);
      await repo.saveConversation(byMessage);
      await repo.saveConversation(none);

      expect(repo.searchConversations('flutter').map((c) => c.sessionId), [byTitle.sessionId, byMessage.sessionId]);
      expect(repo.searchConversations('WIDGETS').map((c) => c.sessionId), [byMessage.sessionId]);
      expect(repo.searchConversations('layout notes').map((c) => c.sessionId), [byTitle.sessionId]);
      expect(repo.searchConversations('zzz'), isEmpty);
      expect(repo.searchConversations('').length, 3);

      // 搜索反映最新消息内容。
      await repo.saveConversation(byTitle.copyWith(messages: const [], title: 'Renamed'));
      expect(repo.searchConversations('flutter').map((c) => c.sessionId), [byMessage.sessionId]);
      expect(repo.searchConversations('renamed').map((c) => c.sessionId), [byTitle.sessionId]);
    });

    test('deleteConversation removes file and index entry but keeps uploaded files', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final attached = await repo.addFile(
        name: 'pic.png',
        mime: 'image/png',
        bytes: [1, 2, 3],
        sessionId: 's-del',
        messageId: 'm-1',
      );
      final keep = _conversation(
        's-keep',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'keep', createdAt: _t(1))],
      );
      final drop = _conversation(
        's-del',
        updatedAt: _t(2),
        messages: [ResourceMessage(id: '2', role: 'user', text: 'drop', createdAt: _t(2))],
      );
      await repo.saveConversation(keep);
      await repo.saveConversation(drop);
      var notifications = 0;
      repo.addListener(() => notifications++);

      await repo.deleteConversation(drop.sessionId);
      expect(notifications, 1);
      expect(repo.conversationById(drop.sessionId), isNull);
      expect(repo.conversations.map((c) => c.sessionId), [keep.sessionId]);
      expect(repo.fileById(attached.id)?.sessionId, 's-del');
      expect(File(attached.localPath).existsSync(), isTrue);
      expect(repo.files.map((f) => f.id), [attached.id]);

      final remainingFiles = Directory(
        '${tempDir.path}${Platform.pathSeparator}conversations',
      ).listSync().whereType<File>().toList();
      expect(remainingFiles.length, 1);

      // 删除不存在的会话不通知、不报错。
      await repo.deleteConversation('missing');
      expect(notifications, 1);

      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.conversationById(drop.sessionId), isNull);
      expect(reopened.conversations.map((c) => c.sessionId), [keep.sessionId]);
      expect(reopened.files.map((f) => f.id), [attached.id]);
    });
  });

  group('recovery and refresh', () {
    test('refresh reloads conversations and files written by another repository instance', () async {
      final writer = await ResourceRepository.open(directory: tempDir);
      final reader = await ResourceRepository.open(directory: tempDir);
      expect(reader.conversations, isEmpty);
      expect(reader.files, isEmpty);

      final conversation = _conversation(
        's-1',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'hello', createdAt: _t(1))],
      );
      await writer.saveConversation(conversation);
      final file = await writer.addFile(name: 'x.txt', mime: 'text/plain', bytes: [9]);

      var notifications = 0;
      reader.addListener(() => notifications++);
      await reader.refresh();
      expect(notifications, 1);
      expect(reader.conversationById('s-1')?.messages.single.text, 'hello');
      expect(reader.fileById(file.id)?.localPath, file.localPath);

      final second = _conversation(
        's-2',
        updatedAt: _t(3),
        pinned: true,
        messages: [ResourceMessage(id: '2', role: 'user', text: 'new', createdAt: _t(3))],
      );
      await writer.saveConversation(second);
      await writer.deleteFile(file.id);
      await reader.refresh();
      expect(reader.conversations.map((c) => c.sessionId), ['s-2', 's-1']);
      expect(reader.fileById(file.id), isNull);
      expect(reader.files, isEmpty);
      expect(notifications, 2);
    });

    test('open skips corrupt conversation files and corrupt index entries without throwing', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final valid = _conversation(
        's-valid',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'ok', createdAt: _t(1))],
      );
      await repo.saveConversation(valid);

      final convDir = Directory('${tempDir.path}${Platform.pathSeparator}conversations');
      File('${convDir.path}${Platform.pathSeparator}broken.json').writeAsStringSync('{not json');
      File('${convDir.path}${Platform.pathSeparator}empty.json').writeAsStringSync('[]');

      final indexFile = File('${tempDir.path}${Platform.pathSeparator}index.json');
      final index = jsonDecode(indexFile.readAsStringSync()) as Map<String, dynamic>;
      (index['files'] as List).addAll([
        'not a map',
        {'id': '', 'name': 'missing id'},
      ]);
      indexFile.writeAsStringSync(jsonEncode(index));

      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.conversations.map((c) => c.sessionId), ['s-valid']);
      expect(reopened.conversationById('s-valid')?.preview, 'ok');
      expect(reopened.files, isEmpty);
    });

    test('corrupt index.json falls back to backup index and scanned conversations', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final file = await repo.addFile(name: 'first.txt', mime: 'text/plain', bytes: [1, 2]);
      final conversation = _conversation(
        's-backup',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'from backup', createdAt: _t(1))],
      );
      // 第二次写索引会把上一份有效索引保存为 index.json.bak（其中含 file）。
      await repo.saveConversation(conversation);

      final indexPath = '${tempDir.path}${Platform.pathSeparator}index.json';
      final backupPath = '$indexPath.bak';
      expect(File(backupPath).existsSync(), isTrue);
      File(indexPath).writeAsStringSync('{corrupted');

      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.fileById(file.id)?.name, 'first.txt');
      expect(reopened.conversationById('s-backup')?.preview, 'from backup');
    });

    test('completely missing index still recovers conversations from directory', () async {
      final repo = await ResourceRepository.open(directory: tempDir);
      final conversation = _conversation(
        's-only',
        updatedAt: _t(1),
        messages: [ResourceMessage(id: '1', role: 'user', text: 'kept', createdAt: _t(1))],
      );
      await repo.saveConversation(conversation);
      File('${tempDir.path}${Platform.pathSeparator}index.json').deleteSync();

      final reopened = await ResourceRepository.open(directory: tempDir);
      expect(reopened.conversations.map((c) => c.sessionId), ['s-only']);
    });
  });

  group('defaultResourceDirectory', () {
    TestWidgetsFlutterBinding.ensureInitialized();
    const channel = MethodChannel('hermes/app');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

    tearDown(() {
      messenger.setMockMethodCallHandler(channel, null);
    });

    test('uses getStorageDir from hermes/app channel', () async {
      String? method;
      messenger.setMockMethodCallHandler(channel, (call) async {
        method = call.method;
        return r'C:\fake\storage';
      });
      final directory = await defaultResourceDirectory();
      expect(method, 'getStorageDir');
      expect(directory.path, endsWith('resources'));
      expect(directory.path, contains('storage'));
      expect(directory.path, isNot(contains('hermes_go_resources')));
    });

    test('falls back to system temp hermes_go_resources when channel fails', () async {
      messenger.setMockMethodCallHandler(channel, (call) async {
        throw PlatformException(code: 'unavailable');
      });
      final directory = await defaultResourceDirectory();
      expect(directory.path, contains('hermes_go_resources'));
      expect(directory.path, endsWith('resources'));
      expect(directory.path, startsWith(Directory.systemTemp.path));

      messenger.setMockMethodCallHandler(channel, (call) async => null);
      final second = await defaultResourceDirectory();
      expect(second.path, directory.path);
    });
  });
}

final _epoch = DateTime.utc(2026, 1, 1);
