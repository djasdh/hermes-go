import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_connection_config.dart';
import 'package:hermes_go/runtime/hermes_remote_login.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

void main() {
  final env = Platform.environment;
  if (env.containsKey('HERMES_TEST_REMOTE_URL')) {
    test('真实远端：用户名密码登录并完成 Hermes 网关握手', () async {
      final target = HermesConnectionConfig(
        mode: HermesConnectionMode.remote,
        url: env['HERMES_TEST_REMOTE_URL']!,
        username: env['HERMES_TEST_REMOTE_USERNAME'] ?? '',
      );
      final session = await loginHermesRemote(target, env['HERMES_TEST_REMOTE_PASSWORD'] ?? '');
      expect(session.isNotEmpty, isTrue);
    });
  }

  test('网关地址保留代理前缀和 IPv6，不接受内嵌凭据', () {
    expect(resolveGatewayUrl('https://example.com/hermes/'), 'wss://example.com/hermes/api/ws');
    expect(resolveGatewayUrl('wss://example.com/api/ws'), 'wss://example.com/api/ws');
    expect(resolveGatewayUrl('[::1]:9120'), 'ws://[::1]:9120/api/ws');
    expect(resolveGatewayUrl('192.168.1.10:9120'), 'ws://192.168.1.10:9120/api/ws');
    for (final bad in ['', ' ', 'https://user:pass@host', 'host?token=secret', 'ftp://host', 'host:99999']) {
      expect(resolveGatewayUrl(bad), isEmpty, reason: bad);
    }
  });

  test('配置回显不含密码、旧令牌或 Cookie', () {
    const local = HermesConnectionConfig();
    expect(local.effectiveCwd, '/root/workspace');
    expect(HermesConnectionConfig.fromMap(local.toMap()).isRemote, isFalse);
    final remote = HermesConnectionConfig.fromMap({
      'mode': 'remote',
      'url': 'http://server:9120?token=secret',
      'token': 'secret',
      'username': 'alice',
      'password': 'secret',
      'cookie': 'secret',
    });
    expect(remote.displayTarget, 'server:9120');
    expect(remote.effectiveCwd, isEmpty);
    expect(remote.toMap().toString(), isNot(contains('secret')));
    expect(HermesConnectionConfig.fromMap(remote.toMap()).username, 'alice');
  });

  for (final failure in [null, 'AUTH_FAILED', 'NO_PASSWORD', 'HTTP_ERROR', 'WS_FAILED']) {
    test('回环登录、票据、网关握手：${failure ?? '成功'}', () async {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      addTearDown(() => server.close(force: true));
      final root = 'http://127.0.0.1:${server.port}';
      final config = HermesConnectionConfig(mode: HermesConnectionMode.remote, url: '$root/prefix', username: 'alice');
      final paths = <String>[];
      server.listen((req) async {
        final res = req.response;
        paths.add(req.uri.path);
        expect(req.uri.query, isEmpty);
        switch (req.uri.path) {
          case '/prefix/api/auth/providers':
            expect(req.method, 'GET');
            res.write(
              jsonEncode({
                'providers': [
                  {'name': 'custom', 'supports_password': failure != 'NO_PASSWORD'},
                ],
              }),
            );
          case '/prefix/auth/password-login':
            expect(req.method, 'POST');
            expect(jsonDecode(await utf8.decoder.bind(req).join()), {
              'provider': 'custom',
              'username': 'alice',
              'password': ' 密码 ',
            });
            if (failure == 'AUTH_FAILED') {
              res.statusCode = 401;
            } else if (failure == 'HTTP_ERROR') {
              res.statusCode = 307;
              res.headers.set('location', '$root/redirect');
            } else {
              res.headers.add('set-cookie', 'hermes_session_at_x="abc=="; HttpOnly; Path=/prefix');
              res.headers.add('set-cookie', 'hermes_webapp_signin_x=xyz; HttpOnly; Path=/prefix');
              res.write('{"ok":true}');
            }
          case '/prefix/api/auth/ws-ticket':
            expect(req.method, 'POST');
            expect(req.headers.value('origin'), root);
            expect(req.headers.value('cookie'), contains('hermes_webapp_signin_x=xyz'));
            expect(req.headers.value('cookie'), contains('abc=='));
            res.write('{"ticket":"single-use"}');
          case '/prefix/api/ws':
            expect(req.headers.value('origin'), root);
            expect(req.headers.value('cookie'), isNull);
            if (failure == 'WS_FAILED') {
              res.statusCode = 403;
              break;
            }
            final socket = await WebSocketTransformer.upgrade(
              req,
              protocolSelector: (protocols) {
                expect(protocols, ['hermes-gateway-v1', 'hermes-gateway-ticket.single-use']);
                return 'hermes-gateway-v1';
              },
            );
            await socket.close();
            return;
          default:
            fail('意外请求：${req.uri.path}');
        }
        await res.close();
      });
      final login = loginHermesRemote(config, ' 密码 ');
      if (failure == null) {
        expect(await login, contains('hermes_webapp_signin_x=xyz'));
        expect(paths, hasLength(4));
      } else {
        await expectLater(login, throwsA(isA<HermesRuntimeException>().having((e) => e.code, 'code', failure)));
      }
    });
  }
}
