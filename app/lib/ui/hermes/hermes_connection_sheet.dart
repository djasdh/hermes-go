import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_connection_config.dart';
import '../../runtime/hermes_remote_login.dart';
import '../../runtime/hermes_runtime_client.dart';

/// 在本机和远端 Hermes Webapp 之间切换。
Future<void> showHermesConnectionSheet(BuildContext context, HermesChatController controller) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    builder: (sheetContext) => Padding(
      padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(sheetContext).bottom),
      child: HermesConnectionPanel(controller: controller),
    ),
  );
}

/// Reusable connection form embedded in the settings sheet.
class HermesConnectionPanel extends StatefulWidget {
  const HermesConnectionPanel({super.key, required this.controller, this.login = loginHermesRemote});

  final HermesChatController controller;
  final Future<String> Function(HermesConnectionConfig, String) login;

  @override
  State<HermesConnectionPanel> createState() => _HermesConnectionPanelState();
}

class _HermesConnectionPanelState extends State<HermesConnectionPanel> {
  late HermesConnectionMode _mode;
  late final TextEditingController _url;
  late final TextEditingController _username;
  final _password = TextEditingController();
  late final TextEditingController _cwd;
  bool _obscurePassword = true;
  bool _testing = false;
  String? _verifiedCookie;
  bool _saving = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    final config = widget.controller.connectionConfig;
    _mode = config.mode;
    _url = TextEditingController(text: config.url);
    _username = TextEditingController(text: config.username);
    _cwd = TextEditingController(text: config.cwd);
  }

  @override
  void dispose() {
    _url.dispose();
    _username.dispose();
    _password.dispose();
    _cwd.dispose();
    super.dispose();
  }

  void _resetResult(String _) {
    if (_verifiedCookie != null || _error != null) {
      setState(() {
        _verifiedCookie = null;
        _error = null;
      });
    }
  }

  Future<void> _save({bool testOnly = false}) async {
    FocusScope.of(context).unfocus();
    final remote = _mode == HermesConnectionMode.remote;
    final next = HermesConnectionConfig(
      mode: _mode,
      url: remote ? _url.text.trim() : '',
      username: remote ? _username.text.trim() : '',
      cwd: _cwd.text,
    );
    final cached = testOnly ? null : _verifiedCookie;
    setState(() {
      _saving = true;
      _testing = testOnly;
      _verifiedCookie = null;
      _error = null;
    });
    try {
      final cookie = remote ? cached ?? await widget.login(next, _password.text) : null;
      if (!mounted) return;
      if (testOnly) {
        setState(() {
          _saving = false;
          _verifiedCookie = cookie;
        });
        return;
      }
      await widget.controller.configure(next, cookie: cookie);
      if (mounted) Navigator.of(context).pop();
    } on HermesRuntimeException catch (failure) {
      if (!mounted) return;
      setState(() {
        _saving = false;
        _error = failure.message ?? failure.code;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() {
        _saving = false;
        _error = '保存连接配置失败';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final remote = _mode == HermesConnectionMode.remote;
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 0, 20, 20),
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text('连接方式', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700)),
            const SizedBox(height: 4),
            Text(
              remote ? '连接服务器上运行 Hermes 的 Webapp 监听器（默认端口 9120）。' : '使用手机内部 PRoot 运行时里的 Hermes。',
              style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
            ),
            const SizedBox(height: 16),
            SegmentedButton<HermesConnectionMode>(
              segments: const [
                ButtonSegment(
                  value: HermesConnectionMode.local,
                  icon: Icon(Icons.phone_android_outlined),
                  label: Text('本机'),
                ),
                ButtonSegment(value: HermesConnectionMode.remote, icon: Icon(Icons.dns_outlined), label: Text('服务器')),
              ],
              selected: {_mode},
              onSelectionChanged: _saving
                  ? null
                  : (selection) => setState(() {
                      _mode = selection.first;
                      _error = null;
                      _verifiedCookie = null;
                    }),
            ),
            if (remote) ...[
              const SizedBox(height: 16),
              TextField(
                controller: _url,
                onChanged: _resetResult,
                enabled: !_saving,
                keyboardType: TextInputType.url,
                autocorrect: false,
                decoration: const InputDecoration(
                  labelText: '服务器地址',
                  hintText: 'http://192.168.1.10:9120 或 https://hermes.example.com',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _username,
                onChanged: _resetResult,
                enabled: !_saving,
                autocorrect: false,
                decoration: const InputDecoration(labelText: '用户名', border: OutlineInputBorder()),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _password,
                onChanged: _resetResult,
                enabled: !_saving,
                obscureText: _obscurePassword,
                autocorrect: false,
                enableSuggestions: false,
                decoration: InputDecoration(
                  labelText: '密码',
                  hintText: '请输入服务器登录密码',
                  border: const OutlineInputBorder(),
                  suffixIcon: IconButton(
                    tooltip: _obscurePassword ? '显示密码' : '隐藏密码',
                    onPressed: () => setState(() => _obscurePassword = !_obscurePassword),
                    icon: Icon(_obscurePassword ? Icons.visibility_outlined : Icons.visibility_off_outlined),
                  ),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _cwd,
                enabled: !_saving,
                autocorrect: false,
                decoration: const InputDecoration(
                  labelText: '工作目录（可选）',
                  hintText: '留空使用服务器默认目录',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              OutlinedButton.icon(
                onPressed: _saving ? null : () => _save(testOnly: true),
                icon: const Icon(Icons.network_check),
                label: Text(_saving && _testing ? '正在测试…' : '测试连接'),
              ),
              if (_verifiedCookie != null) Text('登录成功，网关握手正常。保存并连接后可在「运行时」查看手机工具注册状态。', style: TextStyle(color: scheme.primary)),
            ],
            if (_error != null) ...[
              const SizedBox(height: 12),
              Text(_error!, style: TextStyle(color: scheme.error, fontSize: 12)),
            ],
            const SizedBox(height: 16),
            FilledButton.icon(
              onPressed: _saving ? null : _save,
              icon: _saving && !_testing
                  ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                  : const Icon(Icons.link),
              label: const Text('保存并切换'),
            ),
          ],
        ),
      ),
    );
  }
}
