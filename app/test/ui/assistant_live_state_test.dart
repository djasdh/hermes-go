import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/ui/assistant/assistant_live_state.dart';

void main() {
  AssistantLiveState state(String caption) => AssistantLiveState(
        status: AssistantLiveStatus.speaking,
        caption: caption,
      );

  test('maps live response content to R-01 moods', () {
    expect(livePetMood(state('太好了，已经成功完成了')), PetMood.happy);
    expect(livePetMood(state('注意，这个操作存在风险')), PetMood.alert);
    expect(livePetMood(state('你是想继续吗？')), PetMood.curious);
    expect(livePetMood(state('我来帮你整理一下')), isNull);
  });

  test('status moods have priority over content parsing', () {
    expect(
      livePetMood(const AssistantLiveState(status: AssistantLiveStatus.thinking, caption: '太好了')),
      PetMood.thinking,
    );
    expect(
      livePetMood(const AssistantLiveState(status: AssistantLiveStatus.listening, caption: '注意')),
      PetMood.curious,
    );
    expect(livePetMood(const AssistantLiveState()), isNull);
  });

  test('uses the latest caption window and detects English responses', () {
    expect(livePetMood(state('${'x' * 240} success, done')), PetMood.happy);
    expect(livePetMood(state('That is dangerous and cannot continue')), PetMood.alert);
    expect(livePetMood(state('Can you continue?')), PetMood.curious);
  });
}
