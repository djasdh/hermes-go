import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../runtime/hermes_runtime_client.dart';

final hermesRuntimeClientProvider = Provider<HermesRuntimeClient>(
  (ref) => HermesRuntimeClient(),
);

/// Starts from a one-shot status read, then follows `connection.state` /
/// process status events from the native EventChannel.
final hermesRuntimeStatusProvider = StreamProvider<HermesRuntimeStatus>((ref) async* {
  final client = ref.watch(hermesRuntimeClientProvider);
  yield await client.status();
  await for (final event in client.events) {
    if (event['type'] != 'status') continue;
    final status = event['status'];
    if (status is Map) {
      yield HermesRuntimeStatus.fromMap(status.cast<Object?, Object?>());
    }
  }
});
