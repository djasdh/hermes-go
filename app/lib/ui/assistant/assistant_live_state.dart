import '../../pet/pet_theme.dart';

/// 直接渲染 `desktop.live.changed` 的完整状态，不用按钮操作推测通话进度。
enum AssistantLiveStatus {
  idle,
  connecting,
  listening,
  speaking,
  thinking;

  static AssistantLiveStatus parse(Object? wire) => switch (wire) {
    'connecting' => connecting,
    'listening' => listening,
    'speaking' => speaking,
    'thinking' => thinking,
    _ => idle,
  };

  bool get active => this != idle;

  String get label => switch (this) {
    idle => '待机',
    connecting => '连接中…',
    listening => '聆听中',
    speaking => '回答中',
    thinking => '思考中…',
  };
}

class AssistantLiveState {
  const AssistantLiveState({
    this.callId = '',
    this.status = AssistantLiveStatus.idle,
    this.muted = false,
    this.screenMode = 'off',
    this.watching = false,
    this.videoPending = false,
    this.caption = '',
    this.error,
  });

  factory AssistantLiveState.fromMap(Map<Object?, Object?> data) {
    final rawCallId = data['callId'];
    final rawCaption = data['caption'];
    final rawError = data['error'];
    final error = rawError is String && rawError.trim().isNotEmpty ? rawError.trim() : null;
    return AssistantLiveState(
      callId: rawCallId is String
          ? rawCallId
          : rawCallId == null
          ? ''
          : '$rawCallId',
      status: AssistantLiveStatus.parse(data['status']),
      muted: data['muted'] == true,
      screenMode: switch (data['screenMode']) {
        'frames' => 'frames',
        'video' => 'video',
        _ => 'off',
      },
      videoPending: data['videoPending'] == true,
      watching: data['watching'] == true,
      caption: rawCaption is String ? rawCaption : '',
      error: error,
    );
  }

  final String callId;
  final AssistantLiveStatus status;
  final bool muted;
  final String screenMode;
  final bool watching;
  final bool videoPending;
  final String caption;
  final String? error;

  bool get active => status.active;
  bool get hasError => error != null && error!.isNotEmpty;
}

/// 语音状态决定持续动作；只有说话时才根据字幕短暂切换表情。
PetMood livePetMood(AssistantLiveState state) {
  if (state.hasError) return PetMood.alert;
  switch (state.status) {
    case AssistantLiveStatus.connecting:
      return PetMood.loading;
    case AssistantLiveStatus.thinking:
      return PetMood.thinking;
    case AssistantLiveStatus.listening:
      return PetMood.listening;
    case AssistantLiveStatus.idle:
      return PetMood.idle;
    case AssistantLiveStatus.speaking:
      return PetMood.speaking;
  }
}

/// 字幕是累计文本，只看最后一个短窗口，避免早先回答中的情绪词长期影响表情。
PetMood? liveCaptionMood(String caption) {
  final text = _liveEmotionWindow(caption);
  if (text.isEmpty) return null;

  // 风险和失败信息优先级最高，避免“太好了，但有一个危险操作”显示开心。
  if (_containsAny(text, const [
    '警告',
    '注意',
    '危险',
    '失败',
    '错误',
    '无法',
    '不能',
    '拒绝',
    '风险',
    'warning',
    'error',
    'failed',
    'cannot',
    'danger',
  ])) {
    return PetMood.alert;
  }

  if (_containsAny(text, const [
    '太好了',
    '完成了',
    '成功',
    '搞定',
    '没问题',
    '当然可以',
    '恭喜',
    '开心',
    'great',
    'done',
    'success',
    'congrat',
    'glad',
  ])) {
    return PetMood.happy;
  }

  if (_looksLikeQuestion(text)) return PetMood.curious;
  return null;
}

String _liveEmotionWindow(String caption) {
  final normalized = caption.replaceAll(RegExp(r'\s+'), ' ').trim();
  if (normalized.isEmpty) return '';
  final start = normalized.length > 180 ? normalized.length - 180 : 0;
  return normalized.substring(start).toLowerCase();
}

bool _containsAny(String text, List<String> candidates) => candidates.any(text.contains);

bool _looksLikeQuestion(String text) {
  if (text.contains('?') || text.contains('？')) return true;
  return RegExp(r'(吗|呢|么|如何|怎么|哪个|哪些|是否|要不要|是不是|what|why|how|which|can you)').hasMatch(text);
}
