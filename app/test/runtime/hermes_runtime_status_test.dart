import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_runtime_client.dart';

void main() {
  test('runtime status parses phase and gateway identity', () {
    final status = HermesRuntimeStatus.fromMap({
      'phase': 'running',
      'bridgeReady': true,
      'connection': 'connected',
      'canonical': true,
      'profileId': 'default',
      'instanceId': 'instance-1',
      'error': null,
    });

    expect(status.phase, HermesRuntimePhase.running);
    expect(status.running, isTrue);
    expect(status.installed, isTrue);
    expect(status.bridgeReady, isTrue);
    expect(status.connection, 'connected');
    expect(status.canonical, isTrue);
    expect(status.profileId, 'default');
    expect(status.instanceId, 'instance-1');
    expect(status.error, isNull);
  });

  test('unknown phase falls back to notInstalled and empty maps are safe', () {
    expect(HermesRuntimeStatus.fromMap(const {}).phase, HermesRuntimePhase.notInstalled);
    expect(
      HermesRuntimeStatus.fromMap(const {'phase': 'unknown'}).phase,
      HermesRuntimePhase.notInstalled,
    );
    expect(HermesRuntimeStatus.fromMap(const {}).bridgeReady, isFalse);
    final installing = HermesRuntimeStatus.fromMap(const {
      'phase': 'installing',
      'installProgress': 42,
    });
    expect(installing.phase, HermesRuntimePhase.installing);
    expect(installing.installed, isFalse);
    expect(installing.installProgress, 42);
  });
}
