/// Connection target for the Node Bridge.
///
/// `local` attaches to the Hermes Gateway inside the app's PRoot rootfs.
/// `remote` dials a server running Hermes with its Webapp listener enabled:
/// the official canonical gateway socket is `/api/ws` with subprotocol
/// `hermes-gateway-v1`, authenticated by `?token=<session token>`.
enum HermesConnectionMode { local, remote }

class HermesConnectionConfig {
  const HermesConnectionConfig({
    this.mode = HermesConnectionMode.local,
    this.url = '',
    this.token = '',
    this.cwd = '',
    this.profileId = '',
  });

  final HermesConnectionMode mode;

  /// Server address as typed by the user: `http(s)://host:port[/prefix]`,
  /// `ws(s)://host:port/...`, or just `host:port`.
  final String url;
  final String token;

  /// Session working directory. Empty means the backend default
  /// (local: `/root/workspace`; remote: server's own default).
  final String cwd;
  final String profileId;

  bool get isRemote => mode == HermesConnectionMode.remote;

  /// WebSocket grant URL handed to `connect {mode:"direct"}`.
  String get connectUrl => resolveGatewayUrl(url, token);

  /// Short label for the status line.
  String get displayTarget {
    if (!isRemote) return '本机';
    final host = _hostOf(connectUrl);
    return host ?? (url.trim().isEmpty ? '服务器' : url.trim());
  }

  String get effectiveCwd {
    final trimmed = cwd.trim();
    if (trimmed.isNotEmpty) return trimmed;
    return isRemote ? '' : '/root/workspace';
  }

  HermesConnectionConfig copyWith({
    HermesConnectionMode? mode,
    String? url,
    String? token,
    String? cwd,
    String? profileId,
  }) =>
      HermesConnectionConfig(
        mode: mode ?? this.mode,
        url: url ?? this.url,
        token: token ?? this.token,
        cwd: cwd ?? this.cwd,
        profileId: profileId ?? this.profileId,
      );

  Map<String, Object?> toMap() => {
        'mode': isRemote ? 'remote' : 'local',
        'url': url.trim(),
        'connectUrl': connectUrl,
        'token': token.trim(),
        'cwd': cwd.trim(),
        'profileId': profileId.trim(),
      };

  factory HermesConnectionConfig.fromMap(Map<Object?, Object?> map) {
    String text(String key) {
      final value = map[key];
      return value is String ? value.trim() : '';
    }

    return HermesConnectionConfig(
      mode: text('mode') == 'remote'
          ? HermesConnectionMode.remote
          : HermesConnectionMode.local,
      url: text('url'),
      token: text('token'),
      cwd: text('cwd'),
      profileId: text('profileId'),
    );
  }
}

/// Turns a user-entered server address into the canonical gateway WebSocket
/// URL: maps http(s) to ws(s), appends `/api/ws` when no socket path is given,
/// and carries [token] as `?token=` unless the URL already has one.
String resolveGatewayUrl(String url, String token) {
  var raw = url.trim();
  if (raw.isEmpty) return '';
  final lower = raw.toLowerCase();
  if (lower.startsWith('http://')) {
    raw = 'ws://${raw.substring(7)}';
  } else if (lower.startsWith('https://')) {
    raw = 'wss://${raw.substring(8)}';
  } else if (!lower.startsWith('ws://') && !lower.startsWith('wss://')) {
    raw = 'ws://$raw';
  }
  final uri = Uri.tryParse(raw);
  if (uri == null || uri.host.isEmpty) return '';
  var path = uri.path;
  if (path.isEmpty || path == '/') {
    path = '/api/ws';
  } else if (!path.endsWith('/api/ws')) {
    path = path.endsWith('/') ? '${path}api/ws' : '$path/api/ws';
  }
  final query = Map<String, String>.from(uri.queryParameters);
  final trimmedToken = token.trim();
  if (trimmedToken.isNotEmpty && !query.containsKey('token')) {
    query['token'] = trimmedToken;
  }
  final buffer = StringBuffer()
    ..write(uri.scheme)
    ..write('://')
    ..write(uri.host);
  if (uri.hasPort) buffer.write(':${uri.port}');
  buffer.write(path);
  if (query.isNotEmpty) {
    buffer.write('?');
    buffer.write(query.entries
        .map((entry) =>
            '${Uri.encodeQueryComponent(entry.key)}=${Uri.encodeQueryComponent(entry.value)}')
        .join('&'));
  }
  return buffer.toString();
}

String? _hostOf(String wsUrl) {
  final uri = Uri.tryParse(wsUrl);
  if (uri == null || uri.host.isEmpty) return null;
  return uri.hasPort ? '${uri.host}:${uri.port}' : uri.host;
}
