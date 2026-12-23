enum HermesConnectionMode { local, remote }

/// 可回显的连接配置。密码和会话 Cookie 不属于此对象。
class HermesConnectionConfig {
  const HermesConnectionConfig({
    this.mode = HermesConnectionMode.local,
    this.url = '',
    this.username = '',
    this.hasSession = false,
    this.cwd = '',
    this.profileId = '',
  });

  final HermesConnectionMode mode;
  final String url;
  final String username;
  final bool hasSession;
  final String cwd;
  final String profileId;

  bool get isRemote => mode == HermesConnectionMode.remote;
  String get connectUrl => resolveGatewayUrl(url);
  String get displayTarget => !isRemote
      ? '本机'
      : connectUrl.isEmpty
      ? '服务器'
      : Uri.parse(connectUrl).authority;
  String get effectiveCwd => cwd.trim().isNotEmpty
      ? cwd.trim()
      : isRemote
      ? ''
      : '/root/workspace';

  Map<String, Object?> toMap() => {
    'mode': isRemote ? 'remote' : 'local',
    'url': url.trim(),
    'connectUrl': connectUrl,
    'username': username.trim(),
    'cwd': cwd.trim(),
    'profileId': profileId.trim(),
  };

  factory HermesConnectionConfig.fromMap(Map<Object?, Object?> map) {
    String text(String key) => map[key] is String ? (map[key] as String).trim() : '';
    return HermesConnectionConfig(
      mode: text('mode') == 'remote' ? HermesConnectionMode.remote : HermesConnectionMode.local,
      url: text('url').split('?').first,
      username: text('username'),
      hasSession: map['hasSession'] == true,
      cwd: text('cwd'),
      profileId: text('profileId'),
    );
  }
}

/// 只接受服务器地址，禁止将旧凭据或查询参数带入登录路径。
String resolveGatewayUrl(String url) {
  final raw = url.trim();
  if (raw.isEmpty || RegExp(r'[\s\\?#@]').hasMatch(raw)) return '';
  final uri = Uri.tryParse(raw.contains('://') ? raw : 'http://$raw');
  if (uri == null || uri.host.isEmpty || uri.port > 65535 || (uri.hasPort && uri.port == 0)) return '';
  final scheme = switch (uri.scheme) {
    'https' || 'wss' => 'wss',
    'http' || 'ws' => 'ws',
    _ => '',
  };
  if (scheme.isEmpty) return '';
  final path = uri.path.replaceFirst(RegExp(r'/+$'), '');
  return uri.replace(scheme: scheme, path: path.endsWith('/api/ws') ? path : '$path/api/ws').toString();
}
