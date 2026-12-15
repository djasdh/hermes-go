import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_connection_config.dart';
import '../../runtime/hermes_runtime_client.dart';

/// Lets the user switch the Bridge between the on-device PRoot Hermes and a
/// remote Hermes server (`hermes webapp --host … --no-open` + session token).
Future<void> showHermesConnectionSheet(
  BuildContext context,
  HermesChatController controller,
) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    builder: (_) => _ConnectionSheet(controller: controller),
  );
}

class _ConnectionSheet extends StatefulWidget {
  const _ConnectionSheet({required this.controller});

  final HermesChatController controller;

  @override
  State<_ConnectionSheet> createState() => _ConnectionSheetState();
}

class _ConnectionSheetState extends State<_ConnectionSheet> {
  late HermesConnectionMode _mode;
  late final TextEditingController _url;
  late final TextEditingController _token;
  late final TextEditingController _cwd;
  bool _obscureToken = true;
  bool _saving = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    final config = widget.controller.connectionConfig;
    _mode = config.mode;
    _url = TextEditingController(text: config.url);
    _token = TextEditingController(text: config.token);
    _cwd = TextEditingController(text: config.cwd);
  }

  @override
  void dispose() {
    _url.dispose();
    _token.dispose();
    _cwd.dispose();
    super.dispose();
  }

  Future<void> _save() async {
    final next = HermesConnectionConfig(
      mode: _mode,
      url: _url.text,
      token: _token.text,
      cwd: _cwd.text,
    );
    if (_mode == HermesConnectionMode.remote && next.connectUrl.isEmpty) {
      setState(() => _error = '请填写有效的服务器地址，例如 http://192.168.1.10:9120');
      return;
    }
    setState(() {
      _saving = true;
      _error = null;
    });
    try {
      await widget.controller.configure(next);
      if (mounted) Navigator.of(context).pop();
    } on HermesRuntimeException catch (failure) {
      if (!mounted) return;
      setState(() {
        _saving = false;
        _error = failure.message ?? failure.code;
      });
    } catch (failure) {
      if (!mounted) return;
      setState(() {
        _saving = false;
        _error = failure.toString();
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final remote = _mode == HermesConnectionMode.remote;
    return Padding(
      padding: EdgeInsets.fromLTRB(
        20,
        0,
        20,
        MediaQuery.of(context).viewInsets.bottom + 20,
      ),
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text(
              '连接方式',
              style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 4),
            Text(
              remote
                  ? '连接服务器上运行 Hermes 的 Webapp 监听器（默认端口 9120）。'
                  : '使用手机内部 PRoot 运行时里的 Hermes。',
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
                ButtonSegment(
                  value: HermesConnectionMode.remote,
                  icon: Icon(Icons.dns_outlined),
                  label: Text('服务器'),
                ),
              ],
              selected: {_mode},
              onSelectionChanged: _saving
                  ? null
                  : (selection) => setState(() => _mode = selection.first),
            ),
            if (remote) ...[
              const SizedBox(height: 16),
              TextField(
                controller: _url,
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
                controller: _token,
                enabled: !_saving,
                obscureText: _obscureToken,
                autocorrect: false,
                enableSuggestions: false,
                decoration: InputDecoration(
                  labelText: '会话令牌（Session Token）',
                  hintText: '服务器 ~/.hermes/.env 里的 HERMES_DASHBOARD_SESSION_TOKEN',
                  border: const OutlineInputBorder(),
                  suffixIcon: IconButton(
                    tooltip: _obscureToken ? '显示' : '隐藏',
                    onPressed: () => setState(() => _obscureToken = !_obscureToken),
                    icon: Icon(
                      _obscureToken ? Icons.visibility_outlined : Icons.visibility_off_outlined,
                    ),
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
            ],
            if (_error != null) ...[
              const SizedBox(height: 12),
              Text(
                _error!,
                style: TextStyle(color: scheme.error, fontSize: 12),
              ),
            ],
            const SizedBox(height: 16),
            FilledButton.icon(
              onPressed: _saving ? null : _save,
              icon: _saving
                  ? const SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.link),
              label: const Text('保存并切换'),
            ),
          ],
        ),
      ),
    );
  }
}
