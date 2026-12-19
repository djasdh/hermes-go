import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../runtime/hermes_runtime_client.dart';
import '../theme/theme.dart';
import 'live_binding.dart';

const _defaultBaseUrl = 'https://api.openai.com/v1';
const _defaultModel = 'gpt-realtime';
const _defaultVoice = 'marin';

const _aliyunDefaultBaseUrl = 'https://dashscope.aliyuncs.com/compatible-mode/v1';
const _aliyunDefaultModel = 'qwen3.8-omni-flash-realtime';
const _aliyunDefaultVoice = 'Tina';

class _ProviderDefaults {
  const _ProviderDefaults(this.baseUrl, this.model, this.voice);

  final String baseUrl;
  final String model;
  final String voice;
}

_ProviderDefaults _providerDefaults(String provider) => provider == 'aliyun'
    ? const _ProviderDefaults(_aliyunDefaultBaseUrl, _aliyunDefaultModel, _aliyunDefaultVoice)
    : const _ProviderDefaults(_defaultBaseUrl, _defaultModel, _defaultVoice);

/// 独立 Live 设置页：选择 Hermes Gateway、OpenAI 兼容或阿里云百炼 Realtime WebRTC。
///
/// 只通过 [LiveBinding.loadSettings] / [LiveBinding.saveSettings] 读写扁平配置，
/// 不读取或展示已保存的 API Key 明文。
class LiveSettingsPage extends StatefulWidget {
  const LiveSettingsPage({super.key, required this.live});

  final LiveBinding live;

  @override
  State<LiveSettingsPage> createState() => _LiveSettingsPageState();
}

class _LiveSettingsPageState extends State<LiveSettingsPage> {
  final _baseUrl = TextEditingController();
  final _apiKey = TextEditingController();
  final _model = TextEditingController();
  final _voice = TextEditingController();

  bool _loading = true;
  bool _loadInFlight = false;
  bool _saving = false;
  bool _saved = false;
  String? _loadError;
  String? _saveError;

  String _provider = 'gateway';
  bool _hasApiKey = false;
  final _features = <String, bool>{};

  void _resetFeatures() {
    for (final key in _features.keys) {
      _features[key] = false;
    }
  }

  Widget _feature(String key, String title, String help) => Material(
    color: Colors.transparent,
    child: SwitchListTile(
      key: ValueKey('live-settings-$key'),
      contentPadding: EdgeInsets.zero,
      title: Text(title),
      subtitle: Text(help),
      value: _features[key] == true,
      onChanged: _saving
          ? null
          : (value) => _markEdited(() {
              if (key == 'voiceOnly' && value) _resetFeatures();
              _features[key] = value;
            }),
    ),
  );
  bool _clearKey = false;
  bool _obscureKey = true;
  String _loadedBaseUrl = _defaultBaseUrl;
  String _loadedProvider = 'gateway';

  String? _baseUrlError;
  String? _apiKeyError;
  String? _modelError;
  String? _voiceError;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(_load());
    });
  }

  @override
  void didUpdateWidget(LiveSettingsPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.live != widget.live && !_saving) {
      _resetForLoad();
      unawaited(_load());
    }
  }

  @override
  void dispose() {
    _baseUrl.dispose();
    _apiKey.dispose();
    _model.dispose();
    _voice.dispose();
    super.dispose();
  }

  void _resetForLoad() {
    _loading = true;
    _loadError = null;
    _saveError = null;
    _saved = false;
    _baseUrlError = null;
    _apiKeyError = null;
    _modelError = null;
    _voiceError = null;
  }

  Future<void> _load() async {
    if (_loadInFlight) return;
    _loadInFlight = true;
    if (mounted) {
      setState(() {
        _loading = true;
        _loadError = null;
        _saveError = null;
        _saved = false;
        _baseUrlError = null;
        _apiKeyError = null;
        _modelError = null;
        _voiceError = null;
      });
    }
    try {
      final raw = await widget.live.loadSettings();
      if (!mounted) return;
      final settings = _parseSettings(raw);
      _applySettings(settings);
      setState(() {
        _loading = false;
        _loadError = null;
      });
    } catch (failure) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _loadError = _describeFailure(failure);
      });
    } finally {
      _loadInFlight = false;
    }
  }

  void _applySettings(_LiveSettings settings) {
    _provider = settings.provider;
    _baseUrl.text = settings.baseUrl;
    _model.text = settings.model;
    _voice.text = settings.voice;
    _loadedBaseUrl = settings.baseUrl;
    _loadedProvider = settings.provider;
    _hasApiKey = settings.hasApiKey;
    _features
      ..clear()
      ..addAll(settings.features);
    _apiKey.clear();
    _clearKey = false;
    _obscureKey = true;
    _baseUrlError = null;
    _apiKeyError = null;
    _modelError = null;
    _voiceError = null;
    _saveError = null;
  }

  void _selectProvider(String provider) {
    if (_saving || provider == _provider) return;
    final currentDefaults = _providerDefaults(_provider);
    final nextDefaults = _providerDefaults(provider);
    void replaceIfDefault(TextEditingController controller, String current, String next) {
      final text = controller.text.trim();
      if (text.isEmpty || text == current) controller.text = next;
    }

    setState(() {
      _provider = provider;
      _resetFeatures();
      if (provider != 'gateway') {
        replaceIfDefault(_baseUrl, currentDefaults.baseUrl, nextDefaults.baseUrl);
        replaceIfDefault(_model, currentDefaults.model, nextDefaults.model);
        replaceIfDefault(_voice, currentDefaults.voice, nextDefaults.voice);
      }
      _baseUrlError = null;
      _apiKeyError = null;
      _modelError = null;
      _voiceError = null;
      _saveError = null;
      _saved = false;
    });
  }

  void _markEdited(VoidCallback? clearFieldError) {
    setState(() {
      _saved = false;
      _saveError = null;
      clearFieldError?.call();
    });
  }

  void _toggleClearKey() {
    if (_saving) return;
    setState(() {
      _clearKey = !_clearKey;
      if (_clearKey) _apiKey.clear();
      _apiKeyError = null;
      _saveError = null;
      _saved = false;
    });
  }

  Future<void> _save() async {
    if (_saving || _loading) return;
    final provider = _provider;
    final baseUrl = _baseUrl.text.trim();
    final model = _model.text.trim();
    final voice = _voice.text.trim();
    final apiKeyInput = _apiKey.text.trim();
    final customProvider = provider != 'gateway';

    String? baseUrlError;
    String? apiKeyError;
    String? modelError;
    String? voiceError;

    if (customProvider) {
      baseUrlError = _validateBaseUrl(baseUrl);
      if (model.isEmpty) modelError = '请填写模型名称';
      if (voice.isEmpty) voiceError = '请填写音色名称';
      if (apiKeyInput.isEmpty &&
          !_clearKey &&
          _hasApiKey &&
          (baseUrl != _loadedBaseUrl || provider != _loadedProvider)) {
        apiKeyError = '语音服务已变更，请重新填写 API Key（旧密钥不会发送到新服务）';
      }
    }

    setState(() {
      _baseUrlError = baseUrlError;
      _apiKeyError = apiKeyError;
      _modelError = modelError;
      _voiceError = voiceError;
      _saveError = null;
      _saved = false;
    });
    if (baseUrlError != null || apiKeyError != null || modelError != null || voiceError != null) {
      return;
    }

    final fallbackDefaults = _providerDefaults(provider);
    final payload = <String, dynamic>{
      'provider': provider,
      'baseUrl': customProvider ? baseUrl : (baseUrl.isEmpty ? _loadedBaseUrl : baseUrl),
      'model': customProvider ? model : (model.isEmpty ? fallbackDefaults.model : model),
      'voice': customProvider ? voice : (voice.isEmpty ? fallbackDefaults.voice : voice),
      if (customProvider) ..._features,
    };
    if (_clearKey) {
      payload['apiKey'] = '';
    } else if (customProvider && apiKeyInput.isNotEmpty) {
      payload['apiKey'] = apiKeyInput;
    }

    setState(() {
      _saving = true;
      _saveError = null;
      _saved = false;
    });
    try {
      final raw = await widget.live.saveSettings(Map<String, dynamic>.from(payload));
      if (!mounted) return;
      final fallbackHasApiKey = payload.containsKey('apiKey') ? (payload['apiKey'] as String).isNotEmpty : _hasApiKey;
      final fallback = _LiveSettings(
        provider: payload['provider'] as String,
        baseUrl: payload['baseUrl'] as String,
        model: payload['model'] as String,
        voice: payload['voice'] as String,
        hasApiKey: fallbackHasApiKey,
      );
      final settings = _parseSettings(raw, fallback: fallback);
      setState(() {
        _saving = false;
        _applySettings(settings);
        _saved = true;
      });
    } catch (failure) {
      if (!mounted) return;
      setState(() {
        _saving = false;
        _saveError = _describeFailure(failure);
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: hermesSystemOverlay(theme.brightness),
      child: Scaffold(
        key: const ValueKey('live-settings-page'),
        backgroundColor: Colors.transparent,
        body: DecoratedBox(
          decoration: BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              colors: [scheme.surface, scheme.surfaceContainerLow],
            ),
          ),
          child: SafeArea(
            child: Column(
              children: [
                _header(context),
                Expanded(child: _body(context)),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _header(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(6, 6, 12, 4),
      child: Row(
        children: [
          IconButton(
            key: const ValueKey('live-settings-back'),
            tooltip: '返回',
            onPressed: () => Navigator.of(context).maybePop(),
            icon: const Icon(Icons.arrow_back_rounded),
          ),
          const SizedBox(width: 2),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Live 设置',
                  style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700, color: scheme.onSurface),
                ),
                Text('语音服务与连接方式', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _body(BuildContext context) {
    if (_loading) {
      final scheme = Theme.of(context).colorScheme;
      return Center(
        key: const ValueKey('live-settings-loading'),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const SizedBox(width: 28, height: 28, child: CircularProgressIndicator(strokeWidth: 2.5)),
            const SizedBox(height: 12),
            Text('正在加载 Live 设置…', style: TextStyle(fontSize: 12.5, color: scheme.onSurfaceVariant)),
          ],
        ),
      );
    }
    if (_loadError != null) return _loadErrorBody(context);
    return _form(context);
  }

  Widget _loadErrorBody(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return SingleChildScrollView(
      key: const ValueKey('live-settings-scroll'),
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
      child: Container(
        key: const ValueKey('live-settings-load-error'),
        padding: const EdgeInsets.all(16),
        decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(16)),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.error_outline, size: 20, color: scheme.onErrorContainer),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '无法加载 Live 设置',
                    style: TextStyle(fontWeight: FontWeight.w700, color: scheme.onErrorContainer),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(_loadError!, style: TextStyle(fontSize: 12.5, height: 1.45, color: scheme.onErrorContainer)),
            const SizedBox(height: 12),
            FilledButton.tonalIcon(
              key: const ValueKey('live-settings-retry'),
              onPressed: _loadInFlight ? null : () => unawaited(_load()),
              icon: const Icon(Icons.refresh_rounded, size: 18),
              label: const Text('重试'),
            ),
          ],
        ),
      ),
    );
  }

  Widget _form(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final customProvider = _provider != 'gateway';
    final providerDescription = switch (_provider) {
      'openai' => '连接 OpenAI 兼容的 Realtime WebRTC 服务端点。',
      'aliyun' => '连接阿里云百炼的 Realtime WebRTC 服务。',
      _ => '默认使用 Hermes Gateway 内置的实时语音服务，无需填写地址或 API Key。',
    };
    return SingleChildScrollView(
      key: const ValueKey('live-settings-scroll'),
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Container(
            key: const ValueKey('live-settings-notice'),
            padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
            decoration: BoxDecoration(color: scheme.secondaryContainer, borderRadius: BorderRadius.circular(14)),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(
                  padding: const EdgeInsets.only(top: 1),
                  child: Icon(Icons.schedule_rounded, size: 17, color: scheme.onSecondaryContainer),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '修改将在下次通话生效；正在进行的通话不受影响。',
                    style: TextStyle(fontSize: 12, height: 1.4, color: scheme.onSecondaryContainer),
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          _sectionCard(
            context,
            title: '语音服务',
            subtitle: '选择 Live 通话使用的实时语音后端。',
            children: [
              SegmentedButton<String>(
                key: const ValueKey('live-settings-provider'),
                segments: const [
                  ButtonSegment<String>(
                    value: 'gateway',
                    label: Text('Hermes Gateway', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
                  ),
                  ButtonSegment<String>(
                    value: 'openai',
                    label: Text('OpenAI 兼容', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
                  ),
                  ButtonSegment<String>(
                    value: 'aliyun',
                    label: Text('阿里云百炼', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
                  ),
                ],
                selected: {_provider},
                showSelectedIcon: false,
                expandedInsets: EdgeInsets.zero,
                onSelectionChanged: _saving || _loading ? null : (selection) => _selectProvider(selection.first),
              ),
              const SizedBox(height: 10),
              Text(providerDescription, style: TextStyle(fontSize: 12, height: 1.45, color: scheme.onSurfaceVariant)),
            ],
          ),
          const SizedBox(height: 12),
          if (customProvider) _customProviderCard(context) else _gatewayCard(context),
          const SizedBox(height: 16),
          if (_saveError != null) ...[
            _errorBanner(
              context,
              key: const ValueKey('live-settings-save-error'),
              message: '保存失败：$_saveError',
              retryKey: const ValueKey('live-settings-save-retry'),
              onRetry: _saving ? null : () => unawaited(_save()),
            ),
            const SizedBox(height: 12),
          ],
          if (_saved) ...[
            Container(
              key: const ValueKey('live-settings-saved'),
              padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
              decoration: BoxDecoration(color: scheme.tertiaryContainer, borderRadius: BorderRadius.circular(14)),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Padding(
                    padding: const EdgeInsets.only(top: 1),
                    child: Icon(Icons.check_circle_outline, size: 18, color: scheme.onTertiaryContainer),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      'Live 设置已保存，下次通话生效。',
                      style: TextStyle(fontSize: 12.5, height: 1.4, color: scheme.onTertiaryContainer),
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(height: 12),
          ],
          FilledButton.icon(
            key: const ValueKey('live-settings-save'),
            onPressed: _saving ? null : () => unawaited(_save()),
            icon: _saving
                ? const SizedBox(width: 17, height: 17, child: CircularProgressIndicator(strokeWidth: 2))
                : const Icon(Icons.save_outlined, size: 19),
            label: Text(_saving ? '正在保存…' : '保存设置'),
          ),
        ],
      ),
    );
  }

  Widget _sectionCard(
    BuildContext context, {
    required String title,
    required String subtitle,
    required List<Widget> children,
  }) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            title,
            style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: scheme.onSurface),
          ),
          const SizedBox(height: 4),
          Text(subtitle, style: TextStyle(fontSize: 12, height: 1.4, color: scheme.onSurfaceVariant)),
          const SizedBox(height: 14),
          ...children,
        ],
      ),
    );
  }

  Widget _gatewayCard(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      key: const ValueKey('live-settings-gateway-info'),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.hub_outlined, size: 19, color: scheme.primary),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '默认 Hermes Gateway',
                  style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: scheme.onSurface),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Text(
            'Live 通话由 Hermes Gateway 统一处理语音会话，使用服务器端已配置的模型与凭据。',
            style: TextStyle(fontSize: 12.5, height: 1.5, color: scheme.onSurfaceVariant),
          ),
          const SizedBox(height: 8),
          Text(
            '如需连接 OpenAI 兼容或阿里云百炼的 Realtime 服务，请切换到对应语音服务。',
            style: TextStyle(fontSize: 12, height: 1.45, color: scheme.onSurfaceVariant),
          ),
        ],
      ),
    );
  }

  Widget _customProviderCard(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final aliyun = _provider == 'aliyun';
    final defaults = _providerDefaults(_provider);
    final apiKeyHelper = switch ((_clearKey, _hasApiKey)) {
      (true, _) => '保存后将清除已保存的 API Key。',
      (false, true) => '已保存 API Key（不回显）。留空保持原值，输入新值可替换。',
      (false, false) => '尚未保存 API Key。填写后会被保存，界面不会回显。',
    };
    final keyHint = switch ((_clearKey, _hasApiKey)) {
      (true, _) => '将清除已保存的 API Key',
      (false, true) => '已保存，留空保持不变',
      (false, false) => '请输入 API Key',
    };
    final title = aliyun ? '阿里云百炼 Realtime WebRTC' : 'OpenAI 兼容 Realtime WebRTC';
    final subtitle = aliyun
        ? '填写百炼业务空间或公共地址（compatible-mode/v1），模型和音色可按需修改。'
        : '通过服务地址建立标准 OpenAI Realtime WebRTC 连接，模型和音色均可编辑。';
    final baseUrlHelper = aliyun
        ? '支持百炼业务空间地址（如 https://ws-xxx.cn-beijing.maas.aliyuncs.com/compatible-mode/v1）或公共地址；仅支持 HTTPS，本机地址可用 HTTP。'
        : '支持 HTTPS；本机 localhost / 127.0.0.1 / ::1 可使用 HTTP。地址可包含端口和路径。';
    final modelHelper = aliyun
        ? '默认 qwen3.8-omni-flash-realtime，可填写百炼支持的 Realtime 模型名称。'
        : '例如 gpt-realtime，可填写兼容服务提供的模型名称。';
    final voiceHelper = aliyun ? '默认 Tina，可填写百炼支持的音色名称。' : '例如 marin，可填写服务支持的音色名称。';
    return Container(
      key: const ValueKey('live-settings-provider-fields'),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerLow,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            title,
            style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: scheme.onSurface),
          ),
          const SizedBox(height: 4),
          Text(subtitle, style: TextStyle(fontSize: 12, height: 1.4, color: scheme.onSurfaceVariant)),
          const SizedBox(height: 14),
          TextField(
            key: const ValueKey('live-settings-base-url'),
            controller: _baseUrl,
            enabled: !_saving,
            keyboardType: TextInputType.url,
            textInputAction: TextInputAction.next,
            autocorrect: false,
            enableSuggestions: false,
            onChanged: (_) => _markEdited(() {
              _baseUrlError = null;
              _resetFeatures();
              _apiKeyError = null;
            }),
            decoration: InputDecoration(
              labelText: '服务地址（Base URL）',
              hintText: defaults.baseUrl,
              helperText: baseUrlHelper,
              helperMaxLines: 4,
              errorText: _baseUrlError,
              errorMaxLines: 3,
            ),
          ),
          const SizedBox(height: 14),
          TextField(
            key: const ValueKey('live-settings-api-key'),
            controller: _apiKey,
            enabled: !_saving,
            obscureText: _obscureKey,
            keyboardType: TextInputType.visiblePassword,
            textInputAction: TextInputAction.done,
            autocorrect: false,
            enableSuggestions: false,
            onChanged: (_) => _markEdited(() {
              _clearKey = false;
              _apiKeyError = null;
            }),
            decoration: InputDecoration(
              labelText: 'API Key',
              hintText: keyHint,
              suffixIcon: IconButton(
                key: const ValueKey('live-settings-api-key-visibility'),
                tooltip: _obscureKey ? '显示' : '隐藏',
                onPressed: _saving ? null : () => setState(() => _obscureKey = !_obscureKey),
                icon: Icon(_obscureKey ? Icons.visibility_outlined : Icons.visibility_off_outlined),
              ),
              errorText: _apiKeyError,
              errorMaxLines: 3,
            ),
          ),
          const SizedBox(height: 6),
          Text(
            apiKeyHelper,
            key: const ValueKey('live-settings-api-key-status'),
            style: TextStyle(
              fontSize: 11.5,
              height: 1.4,
              color: _clearKey || _apiKeyError != null ? scheme.error : scheme.onSurfaceVariant,
            ),
          ),
          if (_hasApiKey) ...[
            const SizedBox(height: 2),
            Align(
              alignment: Alignment.centerLeft,
              child: _clearKey
                  ? TextButton.icon(
                      key: const ValueKey('live-settings-undo-clear-key'),
                      onPressed: _saving ? null : _toggleClearKey,
                      icon: const Icon(Icons.undo_rounded, size: 17),
                      label: const Text('撤销清除'),
                    )
                  : TextButton.icon(
                      key: const ValueKey('live-settings-clear-key'),
                      onPressed: _saving ? null : _toggleClearKey,
                      icon: const Icon(Icons.delete_outline_rounded, size: 17),
                      label: const Text('清除已保存的 API Key'),
                    ),
            ),
          ],
          const SizedBox(height: 10),
          TextField(
            key: const ValueKey('live-settings-model'),
            controller: _model,
            enabled: !_saving,
            textInputAction: TextInputAction.next,
            autocorrect: false,
            enableSuggestions: false,
            onChanged: (_) => _markEdited(() {
              _modelError = null;
              _resetFeatures();
            }),
            decoration: InputDecoration(
              labelText: '模型',
              hintText: defaults.model,
              helperText: modelHelper,
              helperMaxLines: 2,
              errorText: _modelError,
              errorMaxLines: 2,
            ),
          ),
          const SizedBox(height: 14),
          TextField(
            key: const ValueKey('live-settings-voice'),
            controller: _voice,
            enabled: !_saving,
            textInputAction: TextInputAction.done,
            autocorrect: false,
            enableSuggestions: false,
            onChanged: (_) => _markEdited(() => _voiceError = null),
            decoration: InputDecoration(
              labelText: '音色',
              hintText: defaults.voice,
              helperText: voiceHelper,
              helperMaxLines: 2,
              errorText: _voiceError,
              errorMaxLines: 2,
            ),
          ),
          const SizedBox(height: 12),
          _feature('voiceOnly', '纯语音模式', '仅支持语音的模型请开启。下次通话不发送工具定义和屏幕画面，也不能委派任务。'),
          if (_features['voiceOnly'] != true) ...[
            _feature('phoneControl', 'Live 直接操控手机', '需要模型支持工具调用。可读取界面文字、打开应用、点击和输入。下次通话生效。'),
            if (_provider == 'openai') _feature('screenImages', '允许屏幕图片输入', '仅用于支持图片输入的实时模型。允许按需发送截图，连续观看需在通话中单独开启。'),
            if (_provider == 'aliyun')
              _feature('screenVideo', '允许屏幕视频输入', '仅用于支持 WebRTC 视频输入的模型。通话中点击共享屏幕并完成系统授权后才开始发送。'),
          ],
        ],
      ),
    );
  }

  Widget _errorBanner(
    BuildContext context, {
    required Key key,
    required String message,
    Key? retryKey,
    VoidCallback? onRetry,
  }) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      key: key,
      padding: const EdgeInsets.fromLTRB(12, 10, 8, 10),
      decoration: BoxDecoration(color: scheme.errorContainer, borderRadius: BorderRadius.circular(14)),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 1),
            child: Icon(Icons.error_outline, size: 18, color: scheme.onErrorContainer),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(message, style: TextStyle(fontSize: 12.5, height: 1.4, color: scheme.onErrorContainer)),
          ),
          if (onRetry != null)
            TextButton(
              key: retryKey,
              onPressed: onRetry,
              style: TextButton.styleFrom(
                foregroundColor: scheme.onErrorContainer,
                visualDensity: VisualDensity.compact,
              ),
              child: const Text('重试'),
            ),
        ],
      ),
    );
  }

  String? _validateBaseUrl(String raw) {
    if (raw.isEmpty) return '请填写服务地址';
    if (raw.contains(RegExp(r'\s'))) return '服务地址不能包含空格';
    final Uri uri;
    try {
      uri = Uri.parse(raw);
    } on FormatException {
      return '请输入有效的服务地址，例如 https://api.openai.com/v1';
    }
    final scheme = uri.scheme.toLowerCase();
    if (scheme != 'https' && scheme != 'http') {
      return '请输入以 https:// 或 http:// 开头的服务地址';
    }
    if (uri.host.isEmpty) return '请输入有效的服务地址，例如 https://api.openai.com/v1';
    if (uri.userInfo.isNotEmpty) return '服务地址不能包含用户名或密码';
    if (uri.hasQuery || uri.hasFragment) return '服务地址不能包含查询参数或片段';
    try {
      // 触发端口解析，拒绝非法端口（如 https://host:abc）。
      uri.port;
    } on FormatException {
      return '服务地址的端口格式不正确';
    }
    if (scheme == 'http' && !_isLocalHost(uri.host)) {
      return '仅支持 HTTPS，或本机地址（如 http://127.0.0.1:8080）的 HTTP';
    }
    return null;
  }

  bool _isLocalHost(String host) {
    final normalized = host.toLowerCase();
    return normalized == 'localhost' || normalized == '127.0.0.1' || normalized == '::1';
  }

  _LiveSettings _parseSettings(Map<String, dynamic> raw, {_LiveSettings? fallback}) {
    final providerRaw = raw['provider'];
    final provider = providerRaw == 'gateway' || providerRaw == 'openai' || providerRaw == 'aliyun'
        ? providerRaw as String
        : (fallback?.provider ?? 'gateway');
    final defaults = _providerDefaults(provider);
    final baseUrl = _nonEmptyText(raw['baseUrl'], fallback?.baseUrl ?? defaults.baseUrl);
    final model = _nonEmptyText(raw['model'], fallback?.model ?? defaults.model);
    final voice = _nonEmptyText(raw['voice'], fallback?.voice ?? defaults.voice);
    final hasApiKeyRaw = raw['hasApiKey'];
    final hasApiKey = hasApiKeyRaw is bool ? hasApiKeyRaw : (fallback?.hasApiKey ?? false);
    return _LiveSettings(
      provider: provider,
      baseUrl: baseUrl,
      model: model,
      voice: voice,
      hasApiKey: hasApiKey,
      features: {
        for (final key in ['voiceOnly', 'phoneControl', 'screenImages', 'screenVideo'])
          if (raw[key] == true) key: true,
      },
    );
  }

  String _nonEmptyText(Object? value, String fallback) {
    if (value is String) {
      final trimmed = value.trim();
      if (trimmed.isNotEmpty) return trimmed;
    }
    return fallback;
  }

  String _describeFailure(Object failure) {
    if (failure is HermesRuntimeException) return failure.message ?? failure.code;
    if (failure is PlatformException) return failure.message ?? failure.code;
    if (failure is MissingPluginException) return '当前平台不支持 Live 设置';
    final text = failure.toString();
    const prefix = 'Exception: ';
    if (text.startsWith(prefix) && text.length > prefix.length) return text.substring(prefix.length);
    return text;
  }
}

class _LiveSettings {
  const _LiveSettings({
    this.features = const {},
    required this.provider,
    required this.baseUrl,
    required this.model,
    required this.voice,
    required this.hasApiKey,
  });

  final String provider;
  final String baseUrl;
  final String model;
  final String voice;
  final bool hasApiKey;
  final Map<String, bool> features;
}
