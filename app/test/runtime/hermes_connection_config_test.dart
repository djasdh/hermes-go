import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_connection_config.dart';

void main() {
  test('http address becomes canonical gateway websocket URL', () {
    expect(
      resolveGatewayUrl('http://192.168.1.10:9120', 'tok-1'),
      'ws://192.168.1.10:9120/api/ws?token=tok-1',
    );
    expect(
      resolveGatewayUrl('https://hermes.example.com', 'abc'),
      'wss://hermes.example.com/api/ws?token=abc',
    );
  });

  test('reverse-proxy prefixes and explicit ws paths are preserved', () {
    expect(
      resolveGatewayUrl('https://example.com/hermes', 't'),
      'wss://example.com/hermes/api/ws?token=t',
    );
    expect(
      resolveGatewayUrl('wss://example.com/api/ws?token=existing', 'other'),
      'wss://example.com/api/ws?token=existing',
    );
    expect(
      resolveGatewayUrl('192.168.1.10:9120', 't'),
      'ws://192.168.1.10:9120/api/ws?token=t',
    );
  });

  test('empty or invalid addresses resolve to empty', () {
    expect(resolveGatewayUrl('', 't'), '');
    expect(resolveGatewayUrl('   ', 't'), '');
  });

  test('config round-trips through the native map and defaults cwd per mode', () {
    const local = HermesConnectionConfig();
    expect(local.isRemote, isFalse);
    expect(local.effectiveCwd, '/root/workspace');
    expect(HermesConnectionConfig.fromMap(local.toMap()).isRemote, isFalse);

    const remote = HermesConnectionConfig(
      mode: HermesConnectionMode.remote,
      url: 'http://192.168.1.10:9120',
      token: 'secret',
    );
    final map = remote.toMap();
    expect(map['mode'], 'remote');
    expect(map['connectUrl'], 'ws://192.168.1.10:9120/api/ws?token=secret');
    expect(map['cwd'], '');
    expect(remote.effectiveCwd, '');
    expect(remote.displayTarget, '192.168.1.10:9120');

    final decoded = HermesConnectionConfig.fromMap(map);
    expect(decoded.mode, HermesConnectionMode.remote);
    expect(decoded.url, remote.url);
    expect(decoded.token, 'secret');
  });
}
