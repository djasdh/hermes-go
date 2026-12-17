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
    this.caption = '',
    this.error,
  });

  factory AssistantLiveState.fromMap(Map<Object?, Object?> data) {
    final rawCallId = data['callId'];
    final rawCaption = data['caption'];
    final rawError = data['error'];
    final error = rawError is String && rawError.trim().isNotEmpty ? rawError.trim() : null;
    return AssistantLiveState(
      callId: rawCallId is String ? rawCallId : rawCallId == null ? '' : '$rawCallId',
      status: AssistantLiveStatus.parse(data['status']),
      muted: data['muted'] == true,
      caption: rawCaption is String ? rawCaption : '',
      error: error,
    );
  }

  final String callId;
  final AssistantLiveStatus status;
  final bool muted;
  final String caption;
  final String? error;

  bool get active => status.active;
  bool get hasError => error != null && error!.isNotEmpty;
}
