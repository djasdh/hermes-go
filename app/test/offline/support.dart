// 离线设置黑盒测试的公共替身与导航辅助。
//
// 这里冻结 MethodChannel `io.github.djasdh.hermes_go/offline` 的请求参数与
// 返回结构；全部返回 Map，列表统一使用 `items`（索引进度按需求使用
// `sources`）。测试只通过真实首页「⋯ → 设置 → 离线」进入，不 import 任何
// 尚未存在的页面实现。

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/hermes/hermes_home_page.dart';
import 'package:hermes_go/ui/theme/theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

const offlineChannel = MethodChannel('io.github.djasdh.hermes_go/offline');

const offlineEntryModels = '离线模型';
const offlineEntryPermissions = '来源权限';
const offlineEntryIndex = '检索索引';
const offlineEntryStorage = '本地存储';

const offlinePageModels = '模型';
const offlinePagePermissions = '权限';
const offlinePageIndex = '索引';
const offlinePageStorage = '存储';

/// 冻结的离线 channel 替身。所有方法都返回 Map；方法参数也按测试契约校验。
class OfflineChannelMock {
  OfflineChannelMock() {
    _models = <String, Map<String, Object?>>{
      'embedding': <String, Object?>{
        'id': 'embedding',
        'name': 'EmbeddingGemma 2',
        'version': '2.0.0',
        'status': 'ready',
        'installed': true,
        'loaded': true,
        'sizeBytes': 734003200,
        'downloadedBytes': 734003200,
        'speedBytesPerSecond': 0,
        'progress': 1.0,
        'backend': 'litert-lm',
      },
      'vision': <String, Object?>{
        'id': 'vision',
        'name': 'Qwen3-VL 2B',
        'version': '1.0.0',
        'status': 'not_installed',
        'installed': false,
        'loaded': false,
        'sizeBytes': 1000000000,
        'downloadedBytes': 0,
        'speedBytesPerSecond': 0,
        'progress': 0.0,
        'backend': 'litert',
      },
    };
    _permissions = <Map<String, Object?>>[
      {'id': 'images', 'name': '图片', 'status': 'partial', 'requestable': true},
      {'id': 'videos', 'name': '视频', 'status': 'granted', 'requestable': false},
      {'id': 'audio', 'name': '音频', 'status': 'denied', 'requestable': true},
      {'id': 'contacts', 'name': '联系人', 'status': 'granted', 'requestable': false},
      {'id': 'calendar', 'name': '日历', 'status': 'denied', 'requestable': true},
      {'id': 'notifications', 'name': '通知', 'status': 'denied', 'requestable': true},
      {'id': 'listener', 'name': '通知监听', 'status': 'denied', 'requestable': false},
    ];
    _index = _initialIndex();
    _failures = <Map<String, Object?>>[
      {
        'id': 'fail-1',
        'source': 'image',
        'sourceId': 'media-42',
        'reason': 'decode_failed',
        'message': '无法解码这张图片',
        'retryable': true,
        'occurredAt': 1766131200000,
      },
    ];
    _storage = _storageSnapshot();
  }

  final List<MethodCall> calls = <MethodCall>[];
  late Map<String, Map<String, Object?>> _models;
  late List<Map<String, Object?>> _permissions;
  late Map<String, Object?> _index;
  late List<Map<String, Object?>> _failures;
  late Map<String, Object?> _storage;

  void install() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      offlineChannel,
      _handle,
    );
  }

  void uninstall() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(offlineChannel, null);
  }

  List<MethodCall> callsTo(String method) => calls.where((call) => call.method == method).toList();

  MethodCall requireCall(String method) {
    final matches = callsTo(method);
    expect(matches, isNotEmpty, reason: '应通过离线 channel 调用 $method');
    return matches.last;
  }

  static Map<String, Object?> argumentsOf(MethodCall call) {
    final raw = call.arguments;
    if (raw is Map) return raw.cast<String, Object?>();
    return const <String, Object?>{};
  }

  Future<Object?> _handle(MethodCall call) async {
    calls.add(MethodCall(call.method, call.arguments));
    switch (call.method) {
      // ── 模型 ────────────────────────────────────────────────────────────
      case 'models.list':
        return <String, Object?>{'items': _models.values.map(_copy).toList()};
      case 'models.info':
        final id = _requiredId(call);
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.download':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {
          'status': 'downloading',
          'installed': false,
          'loaded': false,
          'downloadedBytes': 250000000,
          'speedBytesPerSecond': 25000000,
          'progress': 0.25,
        });
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.pause':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {'status': 'paused', 'speedBytesPerSecond': 0});
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.resume':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {
          'status': 'downloading',
          'downloadedBytes': 300000000,
          'speedBytesPerSecond': 25000000,
          'progress': 0.3,
        });
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.cancel':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {
          'status': 'not_installed',
          'installed': false,
          'loaded': false,
          'downloadedBytes': 0,
          'speedBytesPerSecond': 0,
          'progress': 0.0,
        });
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.import':
        final id = _requiredId(call);
        final model = _requireModel(id);
        _updateModel(id, {
          'status': 'ready',
          'installed': true,
          'loaded': false,
          'downloadedBytes': model['sizeBytes'],
          'speedBytesPerSecond': 0,
          'progress': 1.0,
        });
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.verify':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {'status': 'ready'});
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.test':
        final id = _requiredId(call);
        _requireModel(id);
        return <String, Object?>{
          'id': id,
          'ok': true,
          'elapsedMs': 42,
          'throughputPerSecond': 12.5,
          'backend': 'cpu',
        };
      case 'models.unload':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {'loaded': false});
        return <String, Object?>{'item': _copy(_model(id))};
      case 'models.delete':
        final id = _requiredId(call);
        _requireModel(id);
        _updateModel(id, {
          'status': 'not_installed',
          'installed': false,
          'loaded': false,
          'downloadedBytes': 0,
          'speedBytesPerSecond': 0,
          'progress': 0.0,
        });
        return <String, Object?>{'item': _copy(_model(id))};

      // ── 权限 ────────────────────────────────────────────────────────────
      case 'permissions.list':
        return <String, Object?>{'items': _permissions.map(_copy).toList()};
      case 'permissions.request':
        final id = _requiredId(call);
        final index = _permissionIndex(id);
        _permissions[index] = <String, Object?>{
          ..._permissions[index],
          'status': 'granted',
          'requestable': false,
        };
        return <String, Object?>{'item': _copy(_permissions[index])};
      case 'permissions.settings':
        final id = _requiredId(call);
        _permissionIndex(id);
        return <String, Object?>{'opened': true};

      // ── 索引 ────────────────────────────────────────────────────────────
      case 'index.status':
        return _copyIndex(_index);
      case 'index.sync':
        _index = <String, Object?>{
          ..._index,
          'state': 'running',
          'running': true,
          'paused': false,
          'completed': 45,
          'progress': 0.36,
          'sources': _updateSource(_index, 'image', {
            'state': 'running',
            'completed': 35,
            'progress': 0.7,
          }),
        };
        return _copyIndex(_index);
      case 'index.pause':
        _index = <String, Object?>{..._index, 'state': 'paused', 'running': false, 'paused': true};
        return _copyIndex(_index);
      case 'index.resume':
        _index = <String, Object?>{..._index, 'state': 'running', 'running': true, 'paused': false};
        return _copyIndex(_index);
      case 'index.rebuild':
        _index = <String, Object?>{
          ..._initialIndex(),
          'state': 'running',
          'running': true,
          'paused': false,
          'completed': 0,
          'total': 125,
          'progress': 0.0,
          'failedCount': 0,
          'sources': [
            for (final source in _initialIndexSources())
              {
                ...source,
                'state': source['enabled'] == true ? 'running' : 'idle',
                'completed': 0,
                'failed': 0,
                'progress': 0.0,
              },
          ],
        };
        return _copyIndex(_index);
      case 'index.clear':
        _index = <String, Object?>{
          ..._index,
          'state': 'idle',
          'running': false,
          'paused': false,
          'completed': 0,
          'total': 125,
          'progress': 0.0,
          'failedCount': 0,
          'sources': [
            for (final source in (_index['sources']! as List).cast<Map<String, Object?>>())
              {
                ...source,
                'state': 'idle',
                'completed': 0,
                'failed': 0,
                'progress': 0.0,
              },
          ],
        };
        return _copyIndex(_index);
      case 'index.configure':
        final args = argumentsOf(call);
        final raw = args['enabledSources'];
        if (raw is! List || raw.any((entry) => entry is! String)) {
          throw PlatformException(code: 'BAD_ARGS', message: 'enabledSources 必须是字符串列表');
        }
        final enabled = raw.cast<String>();
        final sources = (_index['sources']! as List).cast<Map<String, Object?>>();
        final updated = <Map<String, Object?>>[
          for (final source in sources) {...source, 'enabled': enabled.contains(source['id'])},
        ];
        _index = <String, Object?>{..._index, 'sources': updated};
        return _copyIndex(_index);
      case 'index.failures':
        return <String, Object?>{'items': _failures.map(_copy).toList()};

      // ── 存储 ────────────────────────────────────────────────────────────
      case 'storage.stats':
        return _copyStorage(_storage);
      case 'storage.clear':
        final args = argumentsOf(call);
        final category = args['category'];
        if (category is! String) {
          throw PlatformException(code: 'BAD_ARGS', message: 'category 必填');
        }
        final items = (_storage['items']! as List).cast<Map<String, Object?>>();
        final index = items.indexWhere((item) => item['id'] == category);
        if (index < 0) {
          throw PlatformException(code: 'UNKNOWN_CATEGORY', message: category);
        }
        if (items[index]['clearable'] != true) {
          throw PlatformException(code: 'NOT_CLEARABLE', message: '$category 由独立页面管理');
        }
        final updated = <Map<String, Object?>>[
          for (final item in items)
            if (item['id'] == category) {...item, 'bytes': 0} else {...item},
        ];
        _storage = <String, Object?>{
          'items': updated,
          'totalBytes': updated.fold<int>(0, (sum, item) => sum + (item['bytes']! as int)),
        };
        return _copyStorage(_storage);

      default:
        throw MissingPluginException('mock 未定义离线方法 ${call.method}');
    }
  }

  String _requiredId(MethodCall call) {
    final value = argumentsOf(call)['id'];
    if (value is! String || value.isEmpty) {
      throw PlatformException(code: 'BAD_ARGS', message: '${call.method} 需要 id');
    }
    return value;
  }

  Map<String, Object?> _model(String id) {
    final model = _models[id];
    if (model == null) throw PlatformException(code: 'UNKNOWN_MODEL', message: id);
    return model;
  }

  Map<String, Object?> _requireModel(String id) => _model(id);

  void _updateModel(String id, Map<String, Object?> changes) {
    _models[id] = <String, Object?>{..._model(id), ...changes};
  }

  int _permissionIndex(String id) {
    final index = _permissions.indexWhere((item) => item['id'] == id);
    if (index < 0) throw PlatformException(code: 'UNKNOWN_PERMISSION', message: id);
    return index;
  }

  static List<Map<String, Object?>> _initialIndexSources() => <Map<String, Object?>>[
    {
      'id': 'image',
      'name': '图片',
      'enabled': true,
      'state': 'running',
      'completed': 25,
      'total': 50,
      'failed': 1,
      'progress': 0.5,
    },
    {
      'id': 'video',
      'name': '视频',
      'enabled': true,
      'state': 'running',
      'completed': 10,
      'total': 30,
      'failed': 0,
      'progress': 0.3333,
    },
    {
      'id': 'audio',
      'name': '音频',
      'enabled': true,
      'state': 'idle',
      'completed': 0,
      'total': 20,
      'failed': 0,
      'progress': 0.0,
    },
    {
      'id': 'contact',
      'name': '联系人',
      'enabled': true,
      'state': 'idle',
      'completed': 0,
      'total': 10,
      'failed': 0,
      'progress': 0.0,
    },
    {
      'id': 'calendar',
      'name': '日历',
      'enabled': true,
      'state': 'idle',
      'completed': 0,
      'total': 5,
      'failed': 0,
      'progress': 0.0,
    },
    {
      'id': 'notification',
      'name': '通知',
      'enabled': true,
      'state': 'idle',
      'completed': 0,
      'total': 10,
      'failed': 0,
      'progress': 0.0,
    },
    {
      'id': 'annotation',
      'name': '标注',
      'enabled': false,
      'state': 'idle',
      'completed': 0,
      'total': 0,
      'failed': 0,
      'progress': 0.0,
    },
  ];

  static Map<String, Object?> _initialIndex() => <String, Object?>{
    'state': 'running',
    'running': true,
    'paused': false,
    'completed': 35,
    'total': 125,
    'progress': 0.28,
    'failedCount': 1,
    'sources': _initialIndexSources(),
  };

  static List<Map<String, Object?>> _updateSource(
    Map<String, Object?> status,
    String id,
    Map<String, Object?> changes,
  ) {
    return <Map<String, Object?>>[
      for (final source in (status['sources']! as List).cast<Map<String, Object?>>())
        if (source['id'] == id) <String, Object?>{...source, ...changes} else {...source},
    ];
  }

  static Map<String, Object?> _storageSnapshot({
    int notificationsBytes = 4194304,
    int annotationsBytes = 2097152,
    int cacheBytes = 8388608,
  }) {
    final items = <Map<String, Object?>>[
      {'id': 'models', 'name': '模型文件', 'bytes': 1073741824, 'clearable': false},
      {'id': 'vectors', 'name': '向量索引', 'bytes': 33554432, 'clearable': false},
      {'id': 'notifications', 'name': '通知历史', 'bytes': notificationsBytes, 'clearable': true},
      {'id': 'annotations', 'name': '图像标注', 'bytes': annotationsBytes, 'clearable': true},
      {'id': 'cache', 'name': '临时缓存', 'bytes': cacheBytes, 'clearable': true},
    ];
    return <String, Object?>{
      'items': items,
      'totalBytes': items.fold<int>(0, (sum, item) => sum + (item['bytes']! as int)),
    };
  }

  static Map<String, Object?> _copy(Map<String, Object?> source) => <String, Object?>{...source};

  static Map<String, Object?> _copyIndex(Map<String, Object?> source) => <String, Object?>{
    ...source,
    'sources': [
      for (final entry in (source['sources']! as List).cast<Map<String, Object?>>()) _copy(entry),
    ],
  };

  static Map<String, Object?> _copyStorage(Map<String, Object?> source) => <String, Object?>{
    ...source,
    'items': [
      for (final entry in (source['items']! as List).cast<Map<String, Object?>>()) _copy(entry),
    ],
  };
}

/// 逐帧推进；首页宠物有持续 Ticker，不能用 pumpAndSettle。
Future<void> pumpFrames(WidgetTester tester, [int frames = 12]) async {
  for (var i = 0; i < frames; i++) {
    await tester.pump(const Duration(milliseconds: 50));
  }
}

/// 从真实 App 首页启动，固定 390×844 逻辑尺寸。
Future<void> pumpHermesHome(WidgetTester tester, OfflineChannelMock mock) async {
  mock.install();
  addTearDown(mock.uninstall);
  SharedPreferences.setMockInitialValues(<String, Object>{});
  tester.view.physicalSize = const Size(1170, 2532);
  tester.view.devicePixelRatio = 3.0;
  addTearDown(tester.view.reset);

  await tester.pumpWidget(
    ProviderScope(
      child: MaterialApp(
        theme: buildLightTheme(accent: AppAccent.rhine),
        darkTheme: buildDarkTheme(accent: AppAccent.rhine),
        home: const Scaffold(
          backgroundColor: Colors.transparent,
          body: HermesHomePage(),
        ),
      ),
    ),
  );
  await pumpFrames(tester, 12);
}

/// 真实入口：首页顶栏「更多」→「设置」。
Future<void> openSettings(WidgetTester tester) async {
  final more = find.byTooltip('更多');
  expect(more, findsOneWidget, reason: '首页应保留顶栏「更多」入口');
  await tester.tap(more);
  await pumpFrames(tester, 8);

  final settings = find.text('设置');
  expect(settings, findsOneWidget, reason: '「更多」菜单应提供「设置」入口');
  await tester.ensureVisible(settings);
  await pumpFrames(tester, 4);
  await tester.tap(settings);
  await pumpFrames(tester, 10);
  expect(find.text('连接'), findsOneWidget, reason: '点击设置后应打开真实设置弹层');
}

/// 设置弹层中应有独立「离线」标签，集中放置四个离线能力页面入口。
Future<void> openOfflineTab(WidgetTester tester) async {
  final tab = find.text('离线');
  expect(tab, findsOneWidget, reason: '设置页应提供「离线」标签');
  await tester.tap(tab);
  await pumpFrames(tester, 8);
}

/// 从真实设置入口进入指定离线页面并校验页面标题。
Future<void> openOfflinePage(WidgetTester tester, {required String entry, required String title}) async {
  await openSettings(tester);
  await openOfflineTab(tester);
  final target = find.text(entry);
  expect(target, findsOneWidget, reason: '离线设置应提供「$entry」入口');
  await tester.ensureVisible(target);
  await pumpFrames(tester, 4);
  await tester.tap(target);
  await pumpFrames(tester, 10);
  expect(find.text(title), findsOneWidget, reason: '「$entry」应打开「$title」页面');
}

Finder textMatching(RegExp pattern) {
  return find.byWidgetPredicate((widget) {
    if (widget is! Text) return false;
    final value = widget.data ?? widget.textSpan?.toPlainText();
    return value != null && pattern.hasMatch(value);
  });
}

/// 滚动当前页面的主列表，直到目标出现并可见；目标在当前位置上方也会回到顶部重找。
Future<void> scrollIntoView(WidgetTester tester, Finder target) async {
  if (target.evaluate().isEmpty) {
    final scrollable = find.byWidgetPredicate(
      (widget) =>
          widget is Scrollable &&
          (widget.axisDirection == AxisDirection.down || widget.axisDirection == AxisDirection.up),
    );
    final mainScroll = scrollable.last;
    final state = tester.state<ScrollableState>(mainScroll);
    state.position.jumpTo(state.position.minScrollExtent);
    await pumpFrames(tester, 2);
    if (target.evaluate().isEmpty) {
      await tester.scrollUntilVisible(target, 220, scrollable: mainScroll, maxScrolls: 40);
    }
  }
  await tester.ensureVisible(target);
  await pumpFrames(tester, 4);
}

/// 同一实体行容器：冻结为 ListTile / SwitchListTile / Card 之一。
Finder rowFor(String rowText) {
  final text = find.text(rowText);
  expect(text, findsWidgets, reason: '应显示「$rowText」行');
  for (final rowType in <Finder>[
    find.ancestor(of: text, matching: find.byType(ListTile)),
    find.ancestor(of: text, matching: find.byType(SwitchListTile)),
    find.ancestor(of: text, matching: find.byType(Card)),
  ]) {
    if (rowType.evaluate().isNotEmpty) {
      return rowType.first;
    }
  }
  fail('「$rowText」应位于 ListTile / SwitchListTile / Card 行容器中');
}

/// 在同一实体行里寻找操作按钮。
Finder actionInRow(String rowText, String actionText) {
  return find.descendant(of: rowFor(rowText), matching: find.text(actionText));
}

Future<void> tapRowAction(WidgetTester tester, String rowText, String actionText) async {
  await scrollIntoView(tester, find.text(rowText));
  final action = actionInRow(rowText, actionText);
  expect(action, findsOneWidget, reason: '「$rowText」行应提供「$actionText」按钮');
  await scrollIntoView(tester, action);
  await tester.tap(action);
  await pumpFrames(tester, 8);
}

Finder switchForRow(String rowText) {
  final row = rowFor(rowText);
  final switchFinder = find.descendant(of: row, matching: find.byType(Switch));
  expect(switchFinder, findsOneWidget, reason: '「$rowText」行应提供唯一 Switch');
  return switchFinder;
}

/// 确认 AlertDialog：必须存在且只有一个同名确认按钮。
Future<void> confirmDialog(WidgetTester tester, String confirmText) async {
  final dialog = find.byType(AlertDialog);
  expect(dialog, findsOneWidget, reason: '破坏性操作前应弹出 AlertDialog 确认');
  final action = find.descendant(of: dialog, matching: find.text(confirmText));
  expect(action, findsOneWidget, reason: '确认框应提供「$confirmText」按钮');
  await tester.tap(action);
  await pumpFrames(tester, 8);
}

/// 详情与失败列表等浮层均以「关闭」按钮退出。
Future<void> closeOverlay(WidgetTester tester) async {
  final close = find.text('关闭');
  expect(close, findsWidgets, reason: '详情/失败浮层应提供「关闭」按钮');
  await tester.tap(close.last);
  await pumpFrames(tester, 8);
}
