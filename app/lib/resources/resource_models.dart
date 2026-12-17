/// 资源库本地数据模型：会话、消息、上传文件。
///
/// 所有时间在持久化时统一写为 UTC ISO8601 字符串，读取时还原为 UTC [DateTime]。
library;

String _encodeTime(DateTime value) => value.toUtc().toIso8601String();

DateTime _decodeTime(Object? value, {DateTime? fallback}) {
  if (value is String) {
    final parsed = DateTime.tryParse(value);
    if (parsed != null) return parsed.toUtc();
  }
  return (fallback ?? DateTime.fromMillisecondsSinceEpoch(0, isUtc: true)).toUtc();
}

String _string(Object? value, {String fallback = ''}) => value is String ? value : fallback;

String? _optionalString(Object? value) => value is String && value.isNotEmpty ? value : null;

int _int(Object? value, {int fallback = 0}) {
  if (value is int) return value;
  if (value is num) return value.toInt();
  return fallback;
}

bool _bool(Object? value) => value is bool ? value : false;

class ResourceMessage {
  const ResourceMessage({
    required this.id,
    required this.role,
    required this.text,
    required this.createdAt,
    this.label,
  });

  /// 消息唯一 id（字符串）。
  final String id;

  /// 'user' | 'assistant' | 'tool' | 'command' | 'error' | 'notice' 等。
  final String role;

  final String text;
  final DateTime createdAt;
  final String? label;

  Map<String, dynamic> toJson() => {
    'id': id,
    'role': role,
    'text': text,
    'createdAt': _encodeTime(createdAt),
    if (label != null) 'label': label,
  };

  factory ResourceMessage.fromJson(Map<String, dynamic> json) => ResourceMessage(
    id: _string(json['id']),
    role: _string(json['role'], fallback: 'assistant'),
    text: _string(json['text']),
    createdAt: _decodeTime(json['createdAt']),
    label: _optionalString(json['label']),
  );

  ResourceMessage copyWith({String? id, String? role, String? text, DateTime? createdAt, String? label}) =>
      ResourceMessage(
        id: id ?? this.id,
        role: role ?? this.role,
        text: text ?? this.text,
        createdAt: createdAt ?? this.createdAt,
        label: label ?? this.label,
      );
}

class ResourceConversation {
  const ResourceConversation({
    required this.sessionId,
    required this.title,
    required this.createdAt,
    required this.updatedAt,
    required this.messages,
    this.model,
    this.pinned = false,
    this.remoteDeleted = false,
  });

  final String sessionId;
  final String title;
  final DateTime createdAt;
  final DateTime updatedAt;
  final List<ResourceMessage> messages;
  final String? model;
  final bool pinned;
  final bool remoteDeleted;

  int get messageCount => messages.length;

  /// 最后一条非空消息文本的前约 80 个字符；没有任何非空消息时为 ''。
  String get preview {
    for (var i = messages.length - 1; i >= 0; i--) {
      final raw = messages[i].text.trim();
      if (raw.isEmpty) continue;
      final collapsed = raw.replaceAll(RegExp(r'\s+'), ' ');
      final runes = collapsed.runes;
      if (runes.length <= 80) return collapsed;
      return String.fromCharCodes(runes.take(80));
    }
    return '';
  }

  Map<String, dynamic> toJson() => {
    'version': 1,
    'sessionId': sessionId,
    'title': title,
    'createdAt': _encodeTime(createdAt),
    'updatedAt': _encodeTime(updatedAt),
    'messages': [for (final message in messages) message.toJson()],
    if (model != null) 'model': model,
    'pinned': pinned,
    'remoteDeleted': remoteDeleted,
  };

  factory ResourceConversation.fromJson(Map<String, dynamic> json) {
    final rawMessages = json['messages'];
    final messages = <ResourceMessage>[];
    if (rawMessages is List) {
      for (final raw in rawMessages) {
        if (raw is Map) {
          messages.add(ResourceMessage.fromJson(Map<String, dynamic>.from(raw)));
        }
      }
    }
    final createdAt = _decodeTime(json['createdAt']);
    return ResourceConversation(
      sessionId: _string(json['sessionId']),
      title: _string(json['title']),
      createdAt: createdAt,
      updatedAt: _decodeTime(json['updatedAt'], fallback: createdAt),
      messages: List.unmodifiable(messages),
      model: _optionalString(json['model']),
      pinned: _bool(json['pinned']),
      remoteDeleted: _bool(json['remoteDeleted']),
    );
  }

  ResourceConversation copyWith({
    String? title,
    DateTime? createdAt,
    DateTime? updatedAt,
    List<ResourceMessage>? messages,
    String? model,
    bool? pinned,
    bool? remoteDeleted,
  }) => ResourceConversation(
    sessionId: sessionId,
    title: title ?? this.title,
    createdAt: createdAt ?? this.createdAt,
    updatedAt: updatedAt ?? this.updatedAt,
    messages: messages ?? this.messages,
    model: model ?? this.model,
    pinned: pinned ?? this.pinned,
    remoteDeleted: remoteDeleted ?? this.remoteDeleted,
  );
}

class ResourceFile {
  const ResourceFile({
    required this.id,
    required this.name,
    required this.mime,
    required this.size,
    required this.sha256,
    required this.createdAt,
    required this.localPath,
    this.sessionId,
    this.remotePath,
    this.messageId,
    this.status = 'local',
  });

  final String id;
  final String name;
  final String mime;

  /// 字节数。
  final int size;

  /// SHA-256 十六进制摘要。
  final String sha256;
  final DateTime createdAt;

  /// 本地副本绝对路径。
  final String localPath;
  final String? sessionId;
  final String? remotePath;
  final String? messageId;

  /// 'local' | 'sent' | 'failed'。
  final String status;

  bool get isImage => mime.startsWith('image/');

  Map<String, dynamic> toJson() => {
    'id': id,
    'name': name,
    'mime': mime,
    'size': size,
    'sha256': sha256,
    'createdAt': _encodeTime(createdAt),
    'localPath': localPath,
    if (sessionId != null) 'sessionId': sessionId,
    if (remotePath != null) 'remotePath': remotePath,
    if (messageId != null) 'messageId': messageId,
    'status': status,
  };

  factory ResourceFile.fromJson(Map<String, dynamic> json, {required String localPath}) => ResourceFile(
    id: _string(json['id']),
    name: _string(json['name']),
    mime: _string(json['mime'], fallback: 'application/octet-stream'),
    size: _int(json['size']),
    sha256: _string(json['sha256']),
    createdAt: _decodeTime(json['createdAt']),
    localPath: localPath,
    sessionId: _optionalString(json['sessionId']),
    remotePath: _optionalString(json['remotePath']),
    messageId: _optionalString(json['messageId']),
    status: _optionalString(json['status']) ?? 'local',
  );

  ResourceFile copyWith({
    String? name,
    String? mime,
    int? size,
    String? sessionId,
    String? remotePath,
    String? messageId,
    String? status,
    String? localPath,
  }) => ResourceFile(
    id: id,
    name: name ?? this.name,
    mime: mime ?? this.mime,
    size: size ?? this.size,
    sha256: sha256,
    createdAt: createdAt,
    localPath: localPath ?? this.localPath,
    sessionId: sessionId ?? this.sessionId,
    remotePath: remotePath ?? this.remotePath,
    messageId: messageId ?? this.messageId,
    status: status ?? this.status,
  );
}
