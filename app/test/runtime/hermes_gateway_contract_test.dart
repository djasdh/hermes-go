import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_gateway_contract.g.dart';

void main() {
  test('generated catalog covers every method, server request and notification in upstream OpenRPC', () {
    final spec = jsonDecode(
      File('../tooling/contracts/hermes-gateway-v1.0.4.openrpc.json').readAsStringSync(),
    ) as Map<String, Object?>;

    Set<String> namesOf(List<Object?> entries) => {
      for (final entry in entries)
        if (entry is Map) entry['name'] as String,
    };

    final methods = namesOf(spec['methods'] as List<Object?>);
    final canonical = namesOf(spec['x-canonical-methods'] as List<Object?>);
    final requests = namesOf(spec['x-server-requests'] as List<Object?>);
    final notifications = namesOf(spec['x-notifications'] as List<Object?>);

    expect(HermesGatewayContract.methods.keys.toSet(), methods);
    expect(HermesGatewayContract.canonicalMethods.keys.toSet(), canonical);
    expect(HermesGatewayContract.serverRequests.keys.toSet(), requests);
    expect(HermesGatewayContract.notifications.keys.toSet(), notifications);
    expect(HermesGatewayContract.upstreamVersion, '1.0.4');
  });

  test('catalog carries parameter and result field metadata', () {
    final export = HermesGatewayContract.lookupMethod('session.export', canonical: true);
    expect(export, isNotNull);
    expect(export!.requiredParams, ['session_id']);
    expect(export.params, containsAll(['format', 'redact']));
    expect(export.resultFields, containsAll(['format', 'filename', 'content']));

    final describe = HermesGatewayContract.lookupMethod('runtime.describe', canonical: true);
    expect(describe?.resultFields, contains('capabilities'));
    expect(describe?.summary, contains('capabilit'));

    final approval = HermesGatewayContract.lookupServerRequest('approval');
    expect(approval, isNotNull);
    expect(approval!.params, isNotEmpty);

    final notification = HermesGatewayContract.lookupNotification('message.delta');
    expect(notification, isNotNull);
    expect(notification!.payloadFields, contains('text'));

    // canonical wire shape wins for shared names when requested.
    final toolList = HermesGatewayContract.lookupMethod('tools.list', canonical: true);
    expect(toolList, isNotNull);
    expect(toolList!.resultFields, contains('toolsets'));
    expect(toolList.summary, isNotEmpty);
  });
}
