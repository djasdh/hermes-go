import 'dart:convert';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/phone/phone_channel.dart';

import 'support.dart';

final _png = base64Decode(
  'iVBORw0KGgoAAAANSUhEUgAAAAIAAAADCAIAAAA2iEnWAAAAFElEQVR4nGPUiFrAwMDAxMDAgKAAFWIBKNw5NZUAAAAASUVORK5CYII=',
);

Map<String, Object?> _event(String state, int sequence, {int task = 7, int generation = 1}) => {
  'taskId': task,
  'generation': generation,
  'sequence': sequence,
  'state': state,
  'width': state == 'frame' ? 2 : 0,
  'height': state == 'frame' ? 3 : 0,
  'imageBytes': state == 'frame' ? _png : null,
};

Map<String, Object?> parallelStatus({int configured = 1, int effective = 1, int held = 0, String? reason}) {
  final base = phoneStatus(a11y: true);
  return {
    ...base,
    'parallelLimit': 1,
    'taskProtocol': 1,
    'tasks': [
      {'id': 8, 'active': true, 'backgroundSlot': true},
    ],
    'background': {
      ...(base['background'] as Map),
      'androidOk': true,
      'parallelism': {
        'v': 1,
        'configuredLimit': configured,
        'effectiveLimit': effective,
        'heldSlots': held,
        'reason': reason,
      },
    },
  };
}

const batch = '00000000-0000-4000-8000-000000000001';
final lastAt = DateTime(2026, 12, 13, 10, 42);
Map<String, Object?> interruption({
  String state = 'ready',
  int count = 1,
  String tool = 'android_shell',
  String detail = 'nohup sleep',
}) => {
  'version': 1,
  'state': state,
  'count': count,
  'batchToken': state == 'ready' && count > 0 ? batch : null,
  'error': state == 'error' ? 'writeFailed' : null,
  'last': state == 'ready' && count > 0 ? {'tool': tool, 'detail': detail, 'at': lastAt.millisecondsSinceEpoch} : null,
};

void main() {
  test('preview parser accepts every non-image state and rejects malformed identity', () {
    for (final state in ['off', 'waiting', 'unavailable', 'protected', 'inUse']) {
      final value = PhonePreviewFrame.parse(_event(state, 0));
      expect(value?.state, state);
      expect(value?.imageBytes, isNull);
    }
    for (final malformed in [
      null,
      'frame',
      _event('busy', 1),
      _event('waiting', -1),
      _event('waiting', 1, task: 0),
      _event('waiting', 1, generation: -1),
      {..._event('waiting', 1), 'taskId': 7.0},
    ]) {
      expect(PhonePreviewFrame.parse(malformed), isNull);
    }
    final legacy = PhoneBackgroundStatus.fromMap({});
    expect(legacy.previewVersion, isNull);
    expect(legacy.previewEnabled, isFalse);
  });

  test('frame parser bounds byte payload and geometry independently', () {
    expect(PhonePreviewFrame.parse(_event('frame', 1))?.imageBytes, same(_png));
    expect(PhonePreviewFrame.parse({..._event('frame', 1), 'imageBytes': Uint8List(128 * 1024)}), isNotNull);
    for (final fields in <Map<String, Object?>>[
      {'imageBytes': Uint8List(0)},
      {'imageBytes': Uint8List(128 * 1024 + 1)},
      {
        'imageBytes': [1, 2, 3],
      },
      {'imageBytes': null},
      {'width': 0},
      {'width': 801},
      {'height': 801},
      {'height': 1.5},
    ]) {
      expect(PhonePreviewFrame.parse({..._event('frame', 1), ...fields}), isNull);
    }
  });

  test('strict native capacity parsing preserves held slots above the soft limit', () {
    final status = PhoneStatus.fromMap(parallelStatus(configured: 1, effective: 1, held: 3));
    expect(status.background.parallelism!.heldSlots, 3);
    expect(status.background.parallelism!.configuredLimit, 1);
    expect(status.parallelLimit, 1);
    expect(status.tasks.single.backgroundSlot, isTrue);
    final unavailable = PhoneStatus.fromMap(
      parallelStatus(configured: 3, effective: 0, held: 3, reason: 'connectionRequired'),
    );
    expect(unavailable.background.parallelism!.effectiveLimit, 0);
    expect(PhoneTaskStatus.fromMap({}).backgroundSlot, isNull);
    expect(PhoneTaskStatus.fromMap({'backgroundSlot': 1}).backgroundSlot, isFalse);
    expect(PhoneTaskStatus.fromMap({'backgroundSlot': 'true'}).backgroundSlot, isFalse);
  });

  test('unknown or contradictory native capacity never fabricates available slots', () {
    final valid = <String, Object?>{'v': 1, 'configuredLimit': 3, 'effectiveLimit': 2, 'heldSlots': 1, 'reason': null};
    for (final bad in <Object?>[
      null,
      false,
      '1',
      {},
      {...valid, 'v': 1.0},
      {...valid, 'v': 2},
      {...valid, 'configuredLimit': '3'},
      {...valid, 'configuredLimit': 2.0},
      {...valid, 'configuredLimit': 0},
      {...valid, 'configuredLimit': 4},
      {...valid, 'configuredLimit': 1},
      {...valid, 'effectiveLimit': 1.0},
      {...valid, 'effectiveLimit': -1},
      {...valid, 'effectiveLimit': 4},
      {...valid, 'effectiveLimit': 0},
      {...valid, 'reason': 'invented'},
      {...valid, 'reason': true},
      {...valid, 'heldSlots': 0.0},
      {...valid, 'heldSlots': -1},
      {...valid, 'heldSlots': 4},
    ]) {
      expect(BackgroundParallelism.parse(bad), isNull, reason: '$bad');
    }
    for (final reason in ['off', 'unsupported', 'connectionRequired', 'busy', 'transportSerial']) {
      expect(BackgroundParallelism.parse({...valid, 'effectiveLimit': 0, 'reason': reason}), isNotNull);
    }
    // Removed admission gates: a self-check or an old resource record never zeroes capacity.
    for (final reason in ['resourceRecovery', 'peerUnsupported']) {
      expect(BackgroundParallelism.parse({...valid, 'effectiveLimit': 0, 'reason': reason}), isNull);
    }
  });

  test('only exact versioned native preset metadata enables the setting', () {
    expect(PhoneBackgroundViewport.fromMap({'v': 1, 'preset': 'landscape'}), PhoneBackgroundViewport.landscape);
    for (final input in <Map<Object?, Object?>>[
      {},
      {'v': 1.0, 'preset': 'landscape'},
      {'v': 2, 'preset': 'portrait'},
      {'v': 1, 'preset': 'square'},
      {'v': '1', 'preset': 'portrait'},
    ]) {
      expect(PhoneBackgroundViewport.fromMap(input), isNull);
    }
  });

  test('old native and malformed summaries never invent an acknowledgement token or task', () {
    expect(PhoneStatus.fromMap({}).taskInterruption.visible, isFalse);
    for (final value in [
      {'version': 2},
      {...interruption(), 'count': 1.0},
      {...interruption(), 'batchToken': 'wrong'},
      {...interruption(), 'error': 'loadFailed'},
      {...interruption(state: 'error'), 'batchToken': batch},
    ]) {
      final status = PhoneStatus.fromMap({'taskInterruption': value});
      expect(status.taskInterruption.canAcknowledge, isFalse);
      expect(status.tasks, isEmpty);
      expect(status.task.active, isFalse);
    }
    final status = PhoneStatus.fromMap({'taskInterruption': interruption()});
    expect(status.taskInterruption.canAcknowledge, isTrue);
    expect(status.taskInterruption.lastTool, 'android_shell');
    expect(status.taskInterruption.lastDetail, 'nohup sleep');
    expect(status.taskInterruption.lastAt, lastAt);
    expect(status.copyWith(enabled: true).taskInterruption.batchToken, batch);
    expect(status.tasks, isEmpty);
    // A malformed summary only loses the description, never the record itself.
    final bare = PhoneStatus.fromMap({
      'taskInterruption': {
        ...interruption(),
        'last': {'tool': 3},
      },
    }).taskInterruption;
    expect(bare.canAcknowledge, isTrue);
    expect(bare.lastAt, isNull);
  });
  test('OCR accepts only Boolean wire values and stays out of ordinary writes', () {
    for (final value in <Object?>[null, 0, 1, 'true', {}, []]) {
      expect(PhonePolicies.fromMap({'localOcrEnabled': value}).localOcrEnabled, isNull);
    }
    expect(PhonePolicies.fromMap({}).localOcrEnabled, isNull);
    for (final value in [true, false]) {
      final p = PhonePolicies.fromMap({'localOcrEnabled': value});
      expect(p.localOcrEnabled, value);
      expect(p.withRule('example.app', AppRule.deny).localOcrEnabled, value);
      expect(p.withConfirmMode(PhoneConfirmMode.ask).localOcrEnabled, value);
      expect(p.withUnlock(PhoneUnlock.ownApp, true).localOcrEnabled, value);
      expect(p.toWire().containsKey('localOcrEnabled'), isFalse);
      expect(p.withLocalOcrEnabled(null).localOcrEnabled, isNull);
    }
  });
}
