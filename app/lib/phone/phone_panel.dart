import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'phone_channel.dart';

/// 直接连接 Android 宿主，授权、连接和停止都由本机用户发起。
class PhonePanel extends StatefulWidget {
  const PhonePanel({super.key});

  @override
  State<PhonePanel> createState() => _PhonePanelState();
}

class _PhonePanelState extends State<PhonePanel> {
  final _phone = PhoneChannel();
  late final AppLifecycleListener _lifecycle;
  StreamSubscription<PhoneStatus>? _subscription;
  PhoneStatus? _status;
  bool? _ocr;
  bool _busy = false;
  int _read = 0;

  @override
  void initState() {
    super.initState();
    _lifecycle = AppLifecycleListener(onResume: _refresh);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    _subscription?.cancel();
    super.dispose();
  }

  void _accept(PhoneStatus next) {
    if (!mounted) return;
    final previous = _status?.statusRevision;
    final revision = next.statusRevision;
    if (next.statusRevisionPresent && revision == null) return;
    if (previous != null && (revision == null || revision <= previous)) return;
    setState(() => _status = next);
  }

  Future<void> _refresh() async {
    final read = ++_read;
    final prior = _status;
    final next = await _phone.status();
    if (!mounted || read != _read) return;
    if (!next.ready || (next.statusRevisionPresent && next.statusRevision == null)) {
      // 通道短暂中断不能当成任务已结束，仍允许用户停止。
      if (identical(prior, _status)) {
        setState(() => _status = prior?.copyWith(ready: false, error: next.error) ?? PhoneStatus.notReady(next.error));
      }
      return;
    }
    _accept(next);
    _subscription ??= _phone.statusChanges.listen(_accept, onError: (Object _) => unawaited(_refresh()));
    final policies = await _phone.getPolicies();
    if (mounted && read == _read) setState(() => _ocr = policies?.localOcrEnabled);
  }

  void _notice(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> _run(Future<PhoneResult> Function() action) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final result = await action();
      if (!result.ok) _notice(result.reason ?? '操作未完成，请检查系统授权');
      if (mounted) await _refresh();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggle(bool enabled) async {
    if (enabled) {
      final consent = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('开启手机操控？'),
          content: const Text('授权后可读取屏幕内容并执行点按、输入等操作。无障碍服务需在系统设置中单独开启。关闭手机操控会停止正在执行的任务。'),
          actions: [
            TextButton(onPressed: () => Navigator.pop(context), child: const Text('取消')),
            FilledButton(onPressed: () => Navigator.pop(context, true), child: const Text('开启')),
          ],
        ),
      );
      if (consent != true || !mounted) return;
      await _run(() async => PhoneResult(await _phone.setEnabled(true)));
    } else {
      // 关闭和停止不排在配对或授权请求之后。
      if (!await _phone.setEnabled(false)) _notice('未能关闭手机操控');
      if (mounted) await _refresh();
    }
  }

  Future<void> _pair() async {
    final pairing = await showDialog<(String, int?)>(context: context, builder: (_) => const _PairDialog());
    if (!mounted || pairing == null || _status?.enabled != true) return;
    await _run(() => _phone.adbPair(pairing.$1, port: pairing.$2));
  }

  @override
  Widget build(BuildContext context) {
    final status = _status;
    if (status == null) return const Center(child: CircularProgressIndicator());
    final bg = status.background;
    final available = status.ready && status.enabled && !_busy;
    final tasks = status.tasks.isEmpty ? [status.task] : status.tasks;
    return ListView(
      padding: const EdgeInsets.symmetric(vertical: 12),
      children: [
        SwitchListTile(
          title: const Text('手机操控'),
          subtitle: Text(status.ready ? '由本机管理权限与任务' : status.error ?? phoneNotReadyReason),
          value: status.enabled,
          onChanged: status.enabled || (status.ready && !_busy) ? _toggle : null,
        ),
        for (final task in tasks.where((t) => t.active && t.id != null))
          ListTile(
            title: Text(task.app ?? '任务 ${task.id}'),
            trailing: FilledButton.tonal(
              onPressed: () async {
                if (!await _phone.stopTask(taskId: task.id)) _notice('未能停止该任务');
                if (mounted) await _refresh();
              },
              child: const Text('停止任务'),
            ),
          ),
        if (_busy) const LinearProgressIndicator(),
        if (status.ready) ...[
          ListTile(
            leading: const Icon(Icons.accessibility_new),
            title: const Text('无障碍服务'),
            subtitle: Text(
              status.a11y.ok
                  ? '已连接'
                  : status.a11y.enabled
                  ? '等待系统连接'
                  : '未开启',
            ),
            trailing: const Icon(Icons.open_in_new),
            onTap: () async {
              if (!await _phone.openAccessibilitySettings()) _notice('无法打开无障碍设置');
            },
          ),
          if (_ocr case final enabled?)
            SwitchListTile(
              title: const Text('本地文字识别'),
              subtitle: const Text('使用 ML Kit 在设备上识别文字。SDK 会收集设备型号、应用版本和处理耗时等使用统计。'),
              value: enabled,
              onChanged: _busy
                  ? null
                  : (value) => _run(() async => PhoneResult(await _phone.setLocalOcrEnabled(value))),
            ),
          ListTile(
            leading: const Icon(Icons.screen_search_desktop_outlined),
            title: const Text('测试读屏'),
            enabled: available && status.a11y.ok,
            onTap: () => _run(() async {
              final result = await _phone.testScreen();
              if (result.ok) _notice('读屏成功');
              return PhoneResult(result.ok, result.reason);
            }),
          ),
          if (bg.androidOk) ...[
            const Divider(),
            ListTile(
              title: const Text('后台操控'),
              subtitle: Text(
                bg.effectiveMode == PhonePrivilegedMode.off
                    ? '未启用'
                    : '${bg.effectiveMode.name} · ${bg.effectiveReady ? "已连接" : bg.reason ?? "未就绪"}',
              ),
              trailing: bg.effectiveMode == PhonePrivilegedMode.off
                  ? null
                  : TextButton(
                      onPressed: _busy ? null : () => _run(() => _phone.setBackgroundMode(PhoneBackgroundMode.off)),
                      child: const Text('关闭'),
                    ),
            ),
            ListTile(
              title: const Text('Shizuku'),
              subtitle: Text(
                !bg.shizuku.running
                    ? '服务未启动'
                    : bg.shizuku.granted
                    ? '已授权'
                    : '需授权',
              ),
              trailing: TextButton(
                onPressed: available && bg.shizuku.running
                    ? () => _run(() async {
                        if (!bg.shizuku.granted) return PhoneResult(await _phone.requestShizukuPermission());
                        return _phone.setBackgroundMode(PhoneBackgroundMode.shizuku);
                      })
                    : null,
                child: Text(bg.shizuku.granted ? '使用' : '授权'),
              ),
            ),
            ListTile(
              title: const Text('无线调试'),
              subtitle: Text(
                bg.adb.connected
                    ? '已连接'
                    : bg.adb.paired
                    ? '已配对'
                    : '未配对',
              ),
              trailing: TextButton(
                onPressed: !available
                    ? null
                    : bg.adb.connected
                    ? () => _run(() => _phone.setBackgroundMode(PhoneBackgroundMode.adb))
                    : bg.adb.paired
                    ? () => _run(_phone.adbConnect)
                    : _pair,
                child: Text(
                  bg.adb.connected
                      ? '使用'
                      : bg.adb.paired
                      ? '连接'
                      : '配对',
                ),
              ),
            ),
          ],
        ],
        const Divider(),
        ListTile(leading: const Icon(Icons.refresh), title: const Text('刷新状态'), onTap: _refresh),
        ListTile(
          leading: const Icon(Icons.description_outlined),
          title: const Text('开源许可'),
          onTap: () => showLicensePage(context: context),
        ),
      ],
    );
  }
}

class _PairDialog extends StatefulWidget {
  const _PairDialog();

  @override
  State<_PairDialog> createState() => _PairDialogState();
}

class _PairDialogState extends State<_PairDialog> {
  String _code = '';
  String _port = '';

  @override
  Widget build(BuildContext context) {
    final port = int.tryParse(_port);
    final valid = _code.length == 6 && (_port.isEmpty || port != null && port > 0 && port <= 65535);
    return AlertDialog(
      title: const Text('无线调试配对'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Text('在本机开发者选项的「无线调试」中选择使用配对码配对设备。'),
            TextField(
              decoration: const InputDecoration(labelText: '六位配对码'),
              obscureText: true,
              keyboardType: TextInputType.number,
              inputFormatters: [FilteringTextInputFormatter.digitsOnly],
              maxLength: 6,
              onChanged: (value) => setState(() => _code = value),
            ),
            TextField(
              decoration: const InputDecoration(labelText: '配对端口（可选）'),
              keyboardType: TextInputType.number,
              inputFormatters: [FilteringTextInputFormatter.digitsOnly],
              maxLength: 5,
              onChanged: (value) => setState(() => _port = value),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(context), child: const Text('取消')),
        FilledButton(onPressed: valid ? () => Navigator.pop(context, (_code, port)) : null, child: const Text('配对')),
      ],
    );
  }
}
