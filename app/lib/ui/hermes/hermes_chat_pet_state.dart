import '../../pet/pet_theme.dart';
import '../../runtime/hermes_chat_controller.dart';
import '../../runtime/hermes_runtime_client.dart';

/// 顶栏和消息流共用同一次判断。位置锚定用户消息，不依赖可折叠的思考、工具条目。
typedef ChatPetState = ({
  String? session,
  int? afterUser,
  bool preview,
  PetMood mood,
  String? toolName,
  int toolSeed,
  bool celebrate,
});

ChatPetState chatPetState(HermesChatController chat, {required bool editing, ChatPetState? previous}) {
  int? user;
  HermesChatMessage? latest;
  HermesChatMessage? tool;
  for (final message in chat.messages.reversed) {
    if (message.queued || message.role == HermesChatRole.notice || message.role == HermesChatRole.command) continue;
    if (message.role == HermesChatRole.user) {
      user = message.id;
      break;
    }
    latest ??= message;
    if (message.role == HermesChatRole.tool && message.running) tool ??= message;
  }

  final agents = chat.hasActiveSubagents;
  final active = chat.turnRunning || agents;
  final submitting = chat.submittingPrompt && !active;
  final typing = !active && (editing || chat.voiceRecording);
  final preview = typing || submitting;
  final failed = latest?.role == HermesChatRole.error || latest?.failed == true;
  final status = chat.status;
  final PetMood mood;
  if (chat.error != null || status.phase == HermesRuntimePhase.error || status.connection == 'error') {
    mood = PetMood.alert;
  } else if (chat.pendingPrompt != null) {
    mood = PetMood.curious;
  } else if (chat.preparingChat || submitting) {
    mood = PetMood.spin;
  } else if (agents) {
    mood = PetMood.agents;
  } else if (chat.turnRunning && tool != null) {
    mood = PetMood.tool;
  } else if (failed && !typing) {
    mood = PetMood.alert;
  } else if (chat.turnRunning) {
    mood = latest?.role == HermesChatRole.assistant && latest!.text.isNotEmpty ? PetMood.speaking : PetMood.thinking;
  } else if (chat.commandRunning) {
    mood = PetMood.loading;
  } else {
    mood = typing ? PetMood.listening : PetMood.idle;
  }

  final celebrate =
      mood == PetMood.idle &&
      previous != null &&
      previous.session == chat.sessionId &&
      previous.afterUser == user &&
      !chat.stopRequested &&
      latest?.interrupted != true &&
      !chat.submittingPrompt &&
      (previous.celebrate ||
          switch (previous.mood) {
            PetMood.thinking || PetMood.tool || PetMood.agents || PetMood.speaking => true,
            _ => false,
          });
  return (
    session: chat.sessionId,
    afterUser: user,
    preview: preview,
    mood: mood,
    toolName: mood == PetMood.tool
        ? tool!.toolName ?? 'tool'
        : mood == PetMood.alert && latest?.failed == true
        ? latest?.toolName
        : null,
    // 稳定消息编号区分连续两次同名调用；重绘或工具进度更新不重新抽取序列。
    toolSeed: mood == PetMood.tool ? Object.hash(chat.sessionId, tool!.id, tool.toolId) : 0,
    celebrate: celebrate,
  );
}
