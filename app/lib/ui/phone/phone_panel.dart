import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../l10n/l10n.dart';
import '../../phone/phone_channel.dart';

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
      if (!result.ok) _notice(result.reason ?? appL10n.phoneFailed);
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
          title: Text(appL10n.phoneConsentTitle),
          content: Text(appL10n.phoneConsentBody),
          actions: [
            TextButton(onPressed: () => Navigator.pop(context), child: Text(appL10n.commonCancel)),
            FilledButton(onPressed: () => Navigator.pop(context, true), child: Text(appL10n.phoneEnable)),
          ],
        ),
      );
      if (consent != true || !mounted) return;
      await _run(() async => PhoneResult(await _phone.setEnabled(true)));
    } else {
      // 关闭和停止不排在配对或授权请求之后。
      if (!await _phone.setEnabled(false)) _notice(appL10n.phoneDisableFailed);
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
          title: Text(appL10n.phoneTitle),
          subtitle: Text(status.ready ? appL10n.phoneSubtitle : status.error ?? phoneNotReadyReason),
          value: status.enabled,
          onChanged: status.enabled || (status.ready && !_busy) ? _toggle : null,
        ),
        for (final task in tasks.where((t) => t.active && t.id != null))
          ListTile(
            title: Text(task.app ?? appL10n.phoneTask(task.id!)),
            trailing: FilledButton.tonal(
              onPressed: () async {
                if (!await _phone.stopTask(taskId: task.id)) _notice(appL10n.phoneStopFailed);
                if (mounted) await _refresh();
              },
              child: Text(appL10n.phoneStop),
            ),
          ),
        if (_busy) const LinearProgressIndicator(),
        if (status.ready) ...[
          ListTile(
            leading: const Icon(Icons.accessibility_new),
            title: Text(appL10n.phoneAccessibility),
            subtitle: Text(
              status.a11y.ok
                  ? appL10n.phoneConnected
                  : status.a11y.enabled
                  ? appL10n.phoneWaiting
                  : appL10n.phoneDisabled,
            ),
            trailing: const Icon(Icons.open_in_new),
            onTap: () async {
              if (!await _phone.openAccessibilitySettings()) _notice(appL10n.phoneOpenFailed);
            },
          ),
          if (_ocr case final enabled?)
            SwitchListTile(
              title: Text(appL10n.phoneOcr),
              subtitle: Text(appL10n.phoneOcrDescription),
              value: enabled,
              onChanged: _busy
                  ? null
                  : (value) => _run(() async => PhoneResult(await _phone.setLocalOcrEnabled(value))),
            ),
          ListTile(
            leading: const Icon(Icons.screen_search_desktop_outlined),
            title: Text(appL10n.phoneReadScreen),
            enabled: available && status.a11y.ok,
            onTap: () => _run(() async {
              final result = await _phone.testScreen();
              if (result.ok) _notice(appL10n.phoneReadSuccess);
              return PhoneResult(result.ok, result.reason);
            }),
          ),
          if (bg.androidOk) ...[
            const Divider(),
            ListTile(
              title: Text(appL10n.phoneBackground),
              subtitle: Text(
                bg.effectiveMode == PhonePrivilegedMode.off
                    ? appL10n.phoneOff
                    : '${bg.effectiveMode.name} · ${bg.effectiveReady ? appL10n.phoneConnected : bg.reason ?? appL10n.phoneNotReady}',
              ),
              trailing: bg.effectiveMode == PhonePrivilegedMode.off
                  ? null
                  : TextButton(
                      onPressed: _busy ? null : () => _run(() => _phone.setBackgroundMode(PhoneBackgroundMode.off)),
                      child: Text(appL10n.commonClose),
                    ),
            ),
            ListTile(
              title: const Text('Shizuku'),
              subtitle: Text(
                !bg.shizuku.running
                    ? appL10n.phoneStopped
                    : bg.shizuku.granted
                    ? appL10n.phoneGranted
                    : appL10n.phoneGrantRequired,
              ),
              trailing: TextButton(
                onPressed: available && bg.shizuku.running
                    ? () => _run(() async {
                        if (!bg.shizuku.granted) return PhoneResult(await _phone.requestShizukuPermission());
                        return _phone.setBackgroundMode(PhoneBackgroundMode.shizuku);
                      })
                    : null,
                child: Text(bg.shizuku.granted ? appL10n.phoneUse : appL10n.phoneGrant),
              ),
            ),
            ListTile(
              title: Text(appL10n.phoneDebugging),
              subtitle: Text(
                bg.adb.connected
                    ? appL10n.phoneConnected
                    : bg.adb.paired
                    ? appL10n.phonePaired
                    : appL10n.phoneUnpaired,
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
                      ? appL10n.phoneUse
                      : bg.adb.paired
                      ? appL10n.phoneConnect
                      : appL10n.phonePair,
                ),
              ),
            ),
          ],
        ],
        const Divider(),
        ListTile(leading: const Icon(Icons.refresh), title: Text(appL10n.phoneRefresh), onTap: _refresh),
        ListTile(
          leading: const Icon(Icons.description_outlined),
          title: Text(appL10n.phoneLicenses),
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
      title: Text(appL10n.phonePairTitle),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(appL10n.phonePairHint),
            TextField(
              decoration: InputDecoration(labelText: appL10n.phonePairCode),
              obscureText: true,
              keyboardType: TextInputType.number,
              inputFormatters: [FilteringTextInputFormatter.digitsOnly],
              maxLength: 6,
              onChanged: (value) => setState(() => _code = value),
            ),
            TextField(
              decoration: InputDecoration(labelText: appL10n.phonePairPort),
              keyboardType: TextInputType.number,
              inputFormatters: [FilteringTextInputFormatter.digitsOnly],
              maxLength: 5,
              onChanged: (value) => setState(() => _port = value),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(context), child: Text(appL10n.commonCancel)),
        FilledButton(
          onPressed: valid ? () => Navigator.pop(context, (_code, port)) : null,
          child: Text(appL10n.phonePair),
        ),
      ],
    );
  }
}
