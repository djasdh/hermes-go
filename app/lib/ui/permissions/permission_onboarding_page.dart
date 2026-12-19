import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../phone/phone_channel.dart';

const _permissionAppChannel = MethodChannel('hermes/app');

/// First-launch setup for the permissions that make Hermes useful on Android.
///
/// This page explains each capability before opening a system dialog or
/// settings screen. It is intentionally skippable: feature-specific flows can
/// ask again when the user actually uses the feature.
class PermissionOnboardingPage extends StatefulWidget {
  const PermissionOnboardingPage({super.key, required this.onFinished, this.initialStage = 0});

  final VoidCallback onFinished;
  final int initialStage;

  @override
  State<PermissionOnboardingPage> createState() => _PermissionOnboardingPageState();
}

class _PermissionOnboardingPageState extends State<PermissionOnboardingPage> with WidgetsBindingObserver {
  final _phone = PhoneChannel();
  late var _stage = widget.initialStage.clamp(0, 1);
  var _loading = false;
  var _requesting = <String>{};
  var _notification = false;
  var _microphone = false;
  var _camera = false;
  var _accessibility = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  Future<void> _refresh() async {
    try {
      final raw = await _permissionStatus();
      final phone = await _phone.status();
      if (!mounted) return;
      setState(() {
        _notification = raw['notification'] == true;
        _microphone = raw['microphone'] == true;
        _camera = raw['camera'] == true;
        _accessibility = phone.a11y.enabled;
        _loading = false;
      });
    } catch (_) {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<Map<Object?, Object?>> _permissionStatus() async {
    try {
      return await _permissionAppChannel.invokeMapMethod<Object?, Object?>('permissionStatus') ?? const {};
    } on MissingPluginException {
      return const {};
    } on PlatformException {
      return const {};
    }
  }

  Future<void> _request(String permission) async {
    setState(() => _requesting = {..._requesting, permission});
    try {
      await _permissionAppChannel.invokeMethod<bool>('requestPermission', {'permission': permission});
    } on MissingPluginException {
      // Non-Android builds simply leave the item available to skip.
    } on PlatformException {
      // The status refresh below gives the user the actionable state.
    } finally {
      if (mounted) {
        setState(() => _requesting = {..._requesting}..remove(permission));
        await _refresh();
      }
    }
  }

  Future<void> _openAccessibility() async {
    setState(() => _requesting = {..._requesting, 'accessibility'});
    await _phone.openAccessibilitySettings();
    if (mounted) setState(() => _requesting = {..._requesting}..remove('accessibility'));
  }

  void _finish() => widget.onFinished();

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      body: DecoratedBox(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [scheme.surface, scheme.surfaceContainerLow, scheme.primaryContainer.withValues(alpha: 0.34)],
          ),
        ),
        child: SafeArea(
          child: AnimatedSwitcher(
            duration: const Duration(milliseconds: 260),
            child: _stage == 0 ? _welcome(context) : _permissions(context),
          ),
        ),
      ),
    );
  }

  Widget _welcome(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      key: const ValueKey('permission_welcome'),
      padding: const EdgeInsets.fromLTRB(28, 34, 28, 24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Spacer(),
          Center(
            child: Container(
              width: 118,
              height: 118,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: scheme.primaryContainer,
                boxShadow: [BoxShadow(color: scheme.primary.withValues(alpha: 0.24), blurRadius: 34, spreadRadius: 3)],
              ),
              child: Icon(Icons.auto_awesome_rounded, size: 56, color: scheme.onPrimaryContainer),
            ),
          ),
          const SizedBox(height: 42),
          Text('欢迎来到 Hermes', style: Theme.of(context).textTheme.headlineMedium?.copyWith(fontWeight: FontWeight.w800)),
          const SizedBox(height: 12),
          Text(
            '让你的手机拥有一个可以理解、执行和陪伴你的助手。\n\n我们会先完成几项基础设置，你也可以稍后在设置中继续。',
            style: Theme.of(context).textTheme.bodyLarge?.copyWith(height: 1.55, color: scheme.onSurfaceVariant),
          ),
          const Spacer(),
          FilledButton.icon(
            key: const ValueKey('permission_start'),
            onPressed: () => setState(() => _stage = 1),
            icon: const Icon(Icons.arrow_forward_rounded),
            label: const Text('开始设置'),
            style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(52)),
          ),
          const SizedBox(height: 10),
          Center(
            child: TextButton(
              key: const ValueKey('permission_skip_welcome'),
              onPressed: _finish,
              child: const Text('稍后再说'),
            ),
          ),
        ],
      ),
    );
  }

  Widget _permissions(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final enabled = [_accessibility, _notification, _microphone, _camera].where((value) => value).length;
    return Padding(
      key: const ValueKey('permission_list'),
      padding: const EdgeInsets.fromLTRB(18, 18, 18, 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              IconButton(
                tooltip: '返回',
                onPressed: () => setState(() => _stage = 0),
                icon: const Icon(Icons.arrow_back_rounded),
              ),
              const SizedBox(width: 4),
              const Expanded(
                child: Text('让 Hermes 更好地工作', style: TextStyle(fontSize: 21, fontWeight: FontWeight.w800)),
              ),
              IconButton(
                tooltip: '刷新',
                onPressed: _loading ? null : () => unawaited(_refresh()),
                icon: const Icon(Icons.refresh_rounded),
              ),
            ],
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(14, 0, 14, 16),
            child: Text(
              '根据你要使用的功能，开启对应权限。所有权限都可以稍后在设置中修改。',
              style: TextStyle(color: scheme.onSurfaceVariant, height: 1.4),
            ),
          ),
          Expanded(
            child: _loading
                ? const Center(child: CircularProgressIndicator())
                : ListView(
                    padding: const EdgeInsets.symmetric(horizontal: 2),
                    children: [
                      _permissionCard(
                        context,
                        permission: 'accessibility',
                        icon: Icons.touch_app_rounded,
                        title: '手机操控',
                        description: '允许 Hermes 读取屏幕、点击按钮和输入文字，执行你确认过的手机任务。',
                        enabled: _accessibility,
                        actionLabel: '去开启',
                        onTap: _openAccessibility,
                      ),
                      _permissionCard(
                        context,
                        permission: 'notification',
                        icon: Icons.notifications_none_rounded,
                        title: '通知',
                        description: '用于显示任务完成、需要确认和后台运行状态。',
                        enabled: _notification,
                        actionLabel: '允许',
                        onTap: () => _request('notification'),
                      ),
                      _permissionCard(
                        context,
                        permission: 'microphone',
                        icon: Icons.mic_none_rounded,
                        title: '麦克风',
                        description: '用于语音输入和 Live 语音。文字对话不受影响。',
                        enabled: _microphone,
                        actionLabel: '允许',
                        onTap: () => _request('microphone'),
                      ),
                      _permissionCard(
                        context,
                        permission: 'camera',
                        icon: Icons.photo_camera_outlined,
                        title: '相机',
                        description: '用于拍摄图片并交给 Hermes 分析。选择已有图片无需开启相机。',
                        enabled: _camera,
                        actionLabel: '允许',
                        onTap: () => _request('camera'),
                      ),
                    ],
                  ),
          ),
          const SizedBox(height: 10),
          Text('$enabled / 4 项已开启', style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
          const SizedBox(height: 8),
          FilledButton(
            key: const ValueKey('permission_finish'),
            onPressed: _finish,
            style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(52)),
            child: const Text('完成设置'),
          ),
          Center(
            child: TextButton(
              key: const ValueKey('permission_skip'),
              onPressed: _finish,
              child: const Text('跳过，先进入 Hermes'),
            ),
          ),
        ],
      ),
    );
  }

  Widget _permissionCard(
    BuildContext context, {
    required String permission,
    required IconData icon,
    required String title,
    required String description,
    required bool enabled,
    required String actionLabel,
    required VoidCallback onTap,
  }) {
    final scheme = Theme.of(context).colorScheme;
    final busy = _requesting.contains(permission);
    return Card(
      margin: const EdgeInsets.only(bottom: 10),
      elevation: 0,
      color: enabled ? scheme.primaryContainer.withValues(alpha: 0.55) : scheme.surfaceContainerHigh,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 13, 10, 13),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Container(
              width: 42,
              height: 42,
              decoration: BoxDecoration(
                color: enabled ? scheme.primary : scheme.secondaryContainer,
                borderRadius: BorderRadius.circular(13),
              ),
              child: Icon(
                enabled ? Icons.check_rounded : icon,
                color: enabled ? scheme.onPrimary : scheme.onSecondaryContainer,
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(title, style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w700)),
                  const SizedBox(height: 3),
                  Text(description, style: TextStyle(fontSize: 12, height: 1.35, color: scheme.onSurfaceVariant)),
                  const SizedBox(height: 8),
                  Text(
                    enabled ? '已开启' : '尚未开启',
                    style: TextStyle(
                      fontSize: 12,
                      color: enabled ? scheme.primary : scheme.onSurfaceVariant,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ],
              ),
            ),
            if (!enabled)
              TextButton(
                onPressed: busy ? null : onTap,
                child: busy
                    ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                    : Text(actionLabel),
              ),
          ],
        ),
      ),
    );
  }
}
