import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'resource_models.dart';

/// 应用私有目录下的资源库根目录；原生通道不可用时退回到系统临时目录。
Future<Directory> defaultResourceDirectory() async {
  Directory base;
  try {
    final path = await const MethodChannel('hermes/app').invokeMethod<String>('getStorageDir');
    if (path != null && path.trim().isNotEmpty) {
      base = Directory(path);
    } else {
      base = Directory(_join(Directory.systemTemp.path, 'hermes_go_resources'));
    }
  } catch (_) {
    base = Directory(_join(Directory.systemTemp.path, 'hermes_go_resources'));
  }
  return Directory(_join(base.path, 'resources'));
}

String _join(String a, String b) {
  if (a.endsWith(Platform.pathSeparator) || a.endsWith('/')) return '$a$b';
  return '$a${Platform.pathSeparator}$b';
}

/// 把任意标识/文件名映射为单层安全文件名：不含路径分隔符和控制字符，且不会成为 `.`/`..`。
String _safeComponent(String input, {String fallback = 'item', int maxLength = 120}) {
  var value = input.replaceAll(RegExp(r'[\\/:*?"<>|\x00-\x1f]'), '_').replaceAll(RegExp(r'[. ]+$'), '').trim();
  value = value.replaceAll(RegExp(r'^[. ]+'), '');
  if (value.isEmpty) value = fallback;
  // Windows 保留设备名。
  if (RegExp(r'^(con|prn|aux|nul|com[0-9]|lpt[0-9])$', caseSensitive: false).hasMatch(value)) {
    value = '_$value';
  }
  if (value.runes.length > maxLength) {
    value = String.fromCharCodes(value.runes.take(maxLength));
  }
  return value;
}

String _safeSessionFile(String sessionId) => '${_safeComponent(sessionId, fallback: 'session', maxLength: 100)}.json';

String _safeFileName(String fileId, String name) =>
    '${_safeComponent(fileId, fallback: 'file')}_${_safeComponent(name, fallback: 'file', maxLength: 100)}';

Map<String, dynamic>? _decodeObject(String source) {
  try {
    final decoded = jsonDecode(source);
    if (decoded is Map) return Map<String, dynamic>.from(decoded);
  } catch (_) {
    // 损坏内容由调用方按缺失处理。
  }
  return null;
}

/// 纯 Dart SHA-256（64 轮 FIPS 180-4），不引入额外依赖。
class _Sha256 {
  static const List<int> _k = [
    0x428a2f98,
    0x71374491,
    0xb5c0fbcf,
    0xe9b5dba5,
    0x3956c25b,
    0x59f111f1,
    0x923f82a4,
    0xab1c5ed5,
    0xd807aa98,
    0x12835b01,
    0x243185be,
    0x550c7dc3,
    0x72be5d74,
    0x80deb1fe,
    0x9bdc06a7,
    0xc19bf174,
    0xe49b69c1,
    0xefbe4786,
    0x0fc19dc6,
    0x240ca1cc,
    0x2de92c6f,
    0x4a7484aa,
    0x5cb0a9dc,
    0x76f988da,
    0x983e5152,
    0xa831c66d,
    0xb00327c8,
    0xbf597fc7,
    0xc6e00bf3,
    0xd5a79147,
    0x06ca6351,
    0x14292967,
    0x27b70a85,
    0x2e1b2138,
    0x4d2c6dfc,
    0x53380d13,
    0x650a7354,
    0x766a0abb,
    0x81c2c92e,
    0x92722c85,
    0xa2bfe8a1,
    0xa81a664b,
    0xc24b8b70,
    0xc76c51a3,
    0xd192e819,
    0xd6990624,
    0xf40e3585,
    0x106aa070,
    0x19a4c116,
    0x1e376c08,
    0x2748774c,
    0x34b0bcb5,
    0x391c0cb3,
    0x4ed8aa4a,
    0x5b9cca4f,
    0x682e6ff3,
    0x748f82ee,
    0x78a5636f,
    0x84c87814,
    0x8cc70208,
    0x90befffa,
    0xa4506ceb,
    0xbef9a3f7,
    0xc67178f2,
  ];

  static const List<int> _initial = [
    0x6a09e667,
    0xbb67ae85,
    0x3c6ef372,
    0xa54ff53a,
    0x510e527f,
    0x9b05688c,
    0x1f83d9ab,
    0x5be0cd19,
  ];

  static int _rotR(int x, int n) => ((x >> n) | (x << (32 - n))) & 0xffffffff;

  static String hexDigest(List<int> data) {
    final totalBits = data.length * 8;
    final padLength = (56 - (data.length + 1) % 64) % 64;
    final padded = Uint8List(data.length + 1 + padLength + 8);
    padded.setRange(0, data.length, data);
    padded[data.length] = 0x80;
    final lengthOffset = padded.length - 8;
    for (var i = 0; i < 8; i++) {
      padded[lengthOffset + i] = (totalBits >> (56 - i * 8)) & 0xff;
    }

    final h = List<int>.from(_initial);
    final w = Uint32List(64);
    for (var offset = 0; offset < padded.length; offset += 64) {
      for (var i = 0; i < 16; i++) {
        final j = offset + i * 4;
        w[i] = (padded[j] << 24) | (padded[j + 1] << 16) | (padded[j + 2] << 8) | padded[j + 3];
      }
      for (var i = 16; i < 64; i++) {
        final s0 = _rotR(w[i - 15], 7) ^ _rotR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        final s1 = _rotR(w[i - 2], 17) ^ _rotR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) & 0xffffffff;
      }

      var a = h[0];
      var b = h[1];
      var c = h[2];
      var d = h[3];
      var e = h[4];
      var f = h[5];
      var g = h[6];
      var hh = h[7];
      for (var i = 0; i < 64; i++) {
        final s1 = _rotR(e, 6) ^ _rotR(e, 11) ^ _rotR(e, 25);
        final ch = (e & f) ^ ((~e & 0xffffffff) & g);
        final temp1 = (hh + s1 + ch + _k[i] + w[i]) & 0xffffffff;
        final s0 = _rotR(a, 2) ^ _rotR(a, 13) ^ _rotR(a, 22);
        final maj = (a & b) ^ (a & c) ^ (b & c);
        final temp2 = (s0 + maj) & 0xffffffff;
        hh = g;
        g = f;
        f = e;
        e = (d + temp1) & 0xffffffff;
        d = c;
        c = b;
        b = a;
        a = (temp1 + temp2) & 0xffffffff;
      }
      h[0] = (h[0] + a) & 0xffffffff;
      h[1] = (h[1] + b) & 0xffffffff;
      h[2] = (h[2] + c) & 0xffffffff;
      h[3] = (h[3] + d) & 0xffffffff;
      h[4] = (h[4] + e) & 0xffffffff;
      h[5] = (h[5] + f) & 0xffffffff;
      h[6] = (h[6] + g) & 0xffffffff;
      h[7] = (h[7] + hh) & 0xffffffff;
    }
    final buffer = StringBuffer();
    for (final word in h) {
      buffer.write(word.toRadixString(16).padLeft(8, '0'));
    }
    return buffer.toString();
  }
}

/// 资源库本地仓库：会话与上传文件落在磁盘，内存索引通过 [ChangeNotifier] 广播变更。
class ResourceRepository extends ChangeNotifier {
  ResourceRepository._(this._root);

  static const int _indexVersion = 1;
  static final Random _random = Random();

  final Directory _root;
  final Map<String, ResourceConversation> _conversations = {};
  final Map<String, ResourceFile> _files = {};

  /// 打开（或初始化）资源库目录，读取已有的 index.json 与 conversations/ 数据。
  /// 缺失或损坏的文件会被跳过，不会抛出异常。
  static Future<ResourceRepository> open({Directory? directory}) async {
    final root = directory ?? await defaultResourceDirectory();
    await _ensureDir(Directory(_join(root.path, 'conversations')));
    await _ensureDir(Directory(_join(root.path, 'files')));
    final repository = ResourceRepository._(root);
    await repository._load();
    return repository;
  }

  static Future<void> _ensureDir(Directory directory) async {
    if (!await directory.exists()) {
      await directory.create(recursive: true);
    }
  }

  Directory get root => _root;

  Directory get _conversationsDir => Directory(_join(_root.path, 'conversations'));

  Directory get _filesDir => Directory(_join(_root.path, 'files'));

  File get _indexFile => File(_join(_root.path, 'index.json'));

  File get _indexBackupFile => File(_join(_root.path, 'index.json.bak'));

  /// 按 pinned 优先、updatedAt 倒序排列的只读视图。
  List<ResourceConversation> get conversations {
    final list = _conversations.values.toList()..sort(_compareConversations);
    return List.unmodifiable(list);
  }

  /// 按 createdAt 倒序排列的只读视图。
  List<ResourceFile> get files {
    final list = _files.values.toList()..sort(_compareFiles);
    return List.unmodifiable(list);
  }

  ResourceConversation? conversationById(String sessionId) => _conversations[sessionId];

  ResourceFile? fileById(String id) => _files[id];

  static int _compareConversations(ResourceConversation a, ResourceConversation b) {
    if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
    final byUpdated = b.updatedAt.compareTo(a.updatedAt);
    if (byUpdated != 0) return byUpdated;
    return a.sessionId.compareTo(b.sessionId);
  }

  static int _compareFiles(ResourceFile a, ResourceFile b) {
    final byCreated = b.createdAt.compareTo(a.createdAt);
    if (byCreated != 0) return byCreated;
    return a.id.compareTo(b.id);
  }

  Future<void> _load() async {
    _conversations.clear();
    _files.clear();

    var index = await _readIndex(_indexFile);
    index ??= await _readIndex(_indexBackupFile);

    // 会话文件本身是完整记录：扫描目录可同时恢复 index 缺失/损坏/过期的会话。
    try {
      if (await _conversationsDir.exists()) {
        await for (final entity in _conversationsDir.list(followLinks: false)) {
          if (entity is! File || !entity.path.toLowerCase().endsWith('.json')) continue;
          try {
            final json = _decodeObject(await entity.readAsString());
            if (json == null) continue;
            final conversation = ResourceConversation.fromJson(json);
            if (conversation.sessionId.isEmpty) continue;
            _conversations[conversation.sessionId] = conversation;
          } catch (_) {
            // 损坏的会话文件跳过。
          }
        }
      }
    } catch (_) {
      // 目录不可读时保持空列表。
    }

    final rawFiles = index?['files'];
    if (rawFiles is List) {
      for (final raw in rawFiles) {
        if (raw is! Map) continue;
        try {
          final json = Map<String, dynamic>.from(raw);
          final id = json['id'];
          final name = json['name'];
          if (id is! String || id.isEmpty) continue;
          final storedPath = json['localPath'];
          final localPath = storedPath is String && storedPath.isNotEmpty
              ? storedPath
              : _join(_filesDir.path, _safeFileName(id, name is String ? name : 'file'));
          final file = ResourceFile.fromJson(json, localPath: localPath);
          _files[file.id] = file;
        } catch (_) {
          // 损坏的索引条目跳过。
        }
      }
    }
  }

  Future<Map<String, dynamic>?> _readIndex(File file) async {
    try {
      if (!await file.exists()) return null;
      final source = await file.readAsString();
      final decoded = _decodeObject(source);
      if (decoded == null) return null;
      return decoded;
    } catch (_) {
      return null;
    }
  }

  Future<void> _writeAtomic(File target, String content) async {
    final parent = target.parent;
    if (!await parent.exists()) await parent.create(recursive: true);
    final temp = File('${target.path}.tmp');
    await temp.writeAsString(content, flush: true);
    try {
      await temp.rename(target.path);
    } catch (_) {
      try {
        if (await target.exists()) await target.delete();
      } catch (_) {
        // 忽略删除失败，下面的 rename 会给出最终结果。
      }
      await temp.rename(target.path);
    }
  }

  Future<void> _writeIndex() async {
    // 保留上一份有效索引作为备份，主索引损坏时可回退。
    try {
      if (await _indexFile.exists()) {
        final previous = await _indexFile.readAsString();
        if (_decodeObject(previous) != null) {
          await _writeAtomic(_indexBackupFile, previous);
        }
      }
    } catch (_) {
      // 备份失败不影响主索引写入。
    }

    final sortedConversations = _conversations.values.toList()..sort(_compareConversations);
    final sortedFiles = _files.values.toList()..sort(_compareFiles);
    final index = <String, dynamic>{
      'version': _indexVersion,
      'updatedAt': DateTime.now().toUtc().toIso8601String(),
      'conversations': [
        for (final conversation in sortedConversations)
          {
            'sessionId': conversation.sessionId,
            'title': conversation.title,
            'createdAt': conversation.createdAt.toUtc().toIso8601String(),
            'updatedAt': conversation.updatedAt.toUtc().toIso8601String(),
            'model': conversation.model,
            'pinned': conversation.pinned,
            'remoteDeleted': conversation.remoteDeleted,
            'messageCount': conversation.messageCount,
            'preview': conversation.preview,
          },
      ],
      'files': [for (final file in sortedFiles) file.toJson()],
    };
    await _writeAtomic(_indexFile, const JsonEncoder.withIndent('  ').convert(index));
  }

  /// 新建或覆盖保存会话，写会话文件并更新 index.json。
  Future<void> saveConversation(ResourceConversation conversation) async {
    await _ensureDir(_conversationsDir);
    final target = File(_join(_conversationsDir.path, _safeSessionFile(conversation.sessionId)));
    await _writeAtomic(target, const JsonEncoder.withIndent('  ').convert(conversation.toJson()));
    _conversations[conversation.sessionId] = conversation;
    await _writeIndex();
    notifyListeners();
  }

  /// 删除会话文件并从索引移除；不删除已上传的文件。
  Future<void> deleteConversation(String sessionId) async {
    final target = File(_join(_conversationsDir.path, _safeSessionFile(sessionId)));
    try {
      if (await target.exists()) await target.delete();
    } catch (_) {
      // 文件缺失或已删除时继续清理索引。
    }
    final removed = _conversations.remove(sessionId) != null;
    if (removed) {
      await _writeIndex();
      notifyListeners();
    }
  }

  String _newFileId() {
    String candidate;
    do {
      final stamp = DateTime.now().toUtc().millisecondsSinceEpoch;
      final suffix = List.generate(4, (_) => _random.nextInt(256).toRadixString(16).padLeft(2, '0')).join();
      candidate = 'file_${stamp}_$suffix';
    } while (_files.containsKey(candidate));
    return candidate;
  }

  /// 把字节写入本地副本并登记到资源库，返回 status 为 'local' 的记录。
  Future<ResourceFile> addFile({
    required String name,
    required String mime,
    required List<int> bytes,
    String? sessionId,
    String? messageId,
  }) async {
    await _ensureDir(_filesDir);
    final id = _newFileId();
    final target = File(_join(_filesDir.path, _safeFileName(id, name)));
    final parent = target.parent;
    if (!await parent.exists()) await parent.create(recursive: true);
    await target.writeAsBytes(bytes, flush: true);
    final absolutePath = target.absolute.path;
    final file = ResourceFile(
      id: id,
      name: name,
      mime: mime,
      size: bytes.length,
      sha256: _Sha256.hexDigest(bytes),
      createdAt: DateTime.now().toUtc(),
      localPath: absolutePath,
      sessionId: sessionId,
      messageId: messageId,
      status: 'local',
    );
    _files[file.id] = file;
    await _writeIndex();
    notifyListeners();
    return file;
  }

  Future<void> _updateFile(String fileId, ResourceFile Function(ResourceFile file) update) async {
    final existing = _files[fileId];
    if (existing == null) return;
    _files[fileId] = update(existing);
    await _writeIndex();
    notifyListeners();
  }

  /// 标记文件已发送，并保存可选的远端路径与会话/消息归属。
  Future<void> markFileSent(String fileId, {required String remotePath, String? sessionId, String? messageId}) =>
      _updateFile(
        fileId,
        (file) => file.copyWith(
          status: 'sent',
          remotePath: remotePath,
          sessionId: sessionId ?? file.sessionId,
          messageId: messageId ?? file.messageId,
        ),
      );

  /// 标记文件发送失败。
  Future<void> markFileFailed(String fileId) => _updateFile(fileId, (file) => file.copyWith(status: 'failed'));

  /// 删除本地文件副本与索引记录；记录不存在或删除失败时返回 false。
  Future<bool> deleteFile(String fileId) async {
    final existing = _files[fileId];
    if (existing == null) return false;
    try {
      final local = File(existing.localPath);
      if (await local.exists()) await local.delete();
    } catch (_) {
      return false;
    }
    _files.remove(fileId);
    await _writeIndex();
    notifyListeners();
    return true;
  }

  bool _matches(String haystack, String needle) => haystack.toLowerCase().contains(needle);

  /// 大小写不敏感地匹配标题或任意消息文本。
  List<ResourceConversation> searchConversations(String query) {
    final needle = query.trim().toLowerCase();
    if (needle.isEmpty) return conversations;
    final list = _conversations.values.where((conversation) {
      if (_matches(conversation.title, needle)) return true;
      for (final message in conversation.messages) {
        if (_matches(message.text, needle)) return true;
      }
      return false;
    }).toList()..sort(_compareConversations);
    return List.unmodifiable(list);
  }

  /// 大小写不敏感地匹配文件名、MIME 或 sessionId。
  List<ResourceFile> searchFiles(String query) {
    final needle = query.trim().toLowerCase();
    if (needle.isEmpty) return files;
    final list = _files.values.where((file) {
      if (_matches(file.name, needle)) return true;
      if (_matches(file.mime, needle)) return true;
      final sessionId = file.sessionId;
      return sessionId != null && _matches(sessionId, needle);
    }).toList()..sort(_compareFiles);
    return List.unmodifiable(list);
  }

  /// 重新从磁盘载入索引，并通知监听者。
  Future<void> refresh() async {
    await _load();
    notifyListeners();
  }
}
