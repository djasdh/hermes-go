import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'hermes_connection_config.dart';
import 'hermes_runtime_client.dart';

// WebSocket.connect 使用 openUrl，禁止跟随重定向把一次性票据带到其他主机。
class _UpgradeClient implements HttpClient {
  _UpgradeClient(this.client);
  final HttpClient client;

  @override
  Future<HttpClientRequest> openUrl(String method, Uri url) async {
    final request = await client.openUrl(method, url);
    request.followRedirects = false;
    return request;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

/// 独立登录并验证网关握手，不连接现有 Bridge，也不创建聊天会话。
Future<String> loginHermesRemote(HermesConnectionConfig config, String password) async {
  if (config.connectUrl.isEmpty) throw const HermesRuntimeException('INVALID_CONFIG', '请填写有效的服务器地址');
  if (config.username.trim().isEmpty || password.isEmpty) {
    throw const HermesRuntimeException('INVALID_CONFIG', '请填写用户名和密码');
  }
  final ws = Uri.parse(config.connectUrl);
  final base = ws.replace(scheme: ws.scheme == 'wss' ? 'https' : 'http').resolve('../');
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 8);
  final cookies = <String, String>{};
  String header() => cookies.entries.map((e) => '${e.key}=${e.value}').join('; ');

  Future<Map<String, dynamic>> request(String path, [Map<String, String>? body]) async {
    final req = await client.openUrl(body == null ? 'GET' : 'POST', base.resolve(path));
    req.followRedirects = false;
    req.headers.set('Origin', base.origin);
    if (cookies.isNotEmpty) req.headers.set(HttpHeaders.cookieHeader, header());
    if (body != null) {
      req.headers.contentType = ContentType.json;
      req.add(utf8.encode(jsonEncode(body)));
    }
    final response = await req.close();
    if (response.statusCode == 401) throw const HermesRuntimeException('AUTH_FAILED', '用户名或密码错误，或登录已失效');
    if (response.statusCode == 429) throw const HermesRuntimeException('LIMITED', '登录过于频繁，请稍后重试');
    if (response.statusCode != 200) {
      throw HermesRuntimeException('HTTP_ERROR', '服务器返回 HTTP ${response.statusCode}，请检查地址和登录设置');
    }
    for (final cookie in response.cookies) {
      if (cookie.secure && base.scheme != 'https') continue;
      if (cookie.value.isEmpty || cookie.maxAge == 0) {
        cookies.remove(cookie.name);
      } else {
        cookies[cookie.name] = cookie.value;
      }
    }
    final bytes = <int>[];
    await for (final chunk in response) {
      if (bytes.length + chunk.length > 65536) throw const FormatException();
      bytes.addAll(chunk);
    }
    final json = jsonDecode(utf8.decode(bytes));
    if (json is! Map<String, dynamic>) throw const FormatException();
    return json;
  }

  Future<String> verify() async {
    final providers = (await request('api/auth/providers'))['providers'];
    if (providers is! List) throw const FormatException();
    final names = providers
        .whereType<Map>()
        .where((p) => p['supports_password'] == true)
        .map((p) => p['name'])
        .whereType<String>()
        .where((name) => name.isNotEmpty);
    if (names.isEmpty) throw const HermesRuntimeException('NO_PASSWORD', '服务器未开启用户名密码登录');
    final login = await request('auth/password-login', {
      'provider': names.contains('basic') ? 'basic' : names.first,
      'username': config.username.trim(),
      'password': password,
    });
    if (login['ok'] != true || cookies.isEmpty) throw const HermesRuntimeException('NO_SESSION', '服务器未返回有效登录会话');
    final ticket = (await request('api/auth/ws-ticket', {}))['ticket'];
    if (ticket is! String || ticket.isEmpty) throw const FormatException();
    const protocol = 'hermes-gateway-v1';
    final socket = await WebSocket.connect(
      ws.toString(),
      customClient: _UpgradeClient(client),
      headers: {'Origin': base.origin},
      protocols: [protocol, 'hermes-gateway-ticket.$ticket'],
    );
    try {
      if (socket.protocol != protocol) throw const HermesRuntimeException('PROTOCOL', '网关未确认 Hermes 协议');
      return header();
    } finally {
      await socket.close();
    }
  }

  try {
    return await verify().timeout(const Duration(seconds: 20));
  } on HermesRuntimeException {
    rethrow;
  } on TimeoutException {
    throw const HermesRuntimeException('TIMEOUT', '连接超时，请检查服务器地址和网络');
  } on FormatException {
    throw const HermesRuntimeException('BAD_RESPONSE', '服务器响应异常，请确认地址指向 Hermes Webapp');
  } on WebSocketException {
    throw const HermesRuntimeException('WS_FAILED', '网关握手失败，请检查 WebSocket 代理配置');
  } catch (_) {
    throw const HermesRuntimeException('NETWORK', '连接失败，请检查网络、服务器地址和证书');
  } finally {
    client.close(force: true);
  }
}
