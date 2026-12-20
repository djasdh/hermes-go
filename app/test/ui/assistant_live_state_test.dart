import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/ui/assistant/assistant_live_state.dart';

void main() {
  test('字幕只提供短暂表情，普通回答持续显示说话动画', () {
    expect(liveCaptionMood('太好了，已经成功完成了'), PetMood.happy);
    expect(liveCaptionMood('注意，这个操作存在风险'), PetMood.alert);
    expect(liveCaptionMood('你是想继续吗？'), PetMood.curious);
    expect(liveCaptionMood('我来帮你整理一下'), isNull);
    expect(livePetMood(const AssistantLiveState(status: AssistantLiveStatus.speaking)), PetMood.speaking);
  });

  test('status moods have priority over content parsing', () {
    expect(
      livePetMood(const AssistantLiveState(status: AssistantLiveStatus.thinking, caption: '太好了')),
      PetMood.thinking,
    );
    expect(
      livePetMood(const AssistantLiveState(status: AssistantLiveStatus.listening, caption: '注意')),
      PetMood.listening,
    );
    expect(livePetMood(const AssistantLiveState()), PetMood.idle);
    expect(livePetMood(const AssistantLiveState(status: AssistantLiveStatus.connecting)), PetMood.loading);
    expect(livePetMood(const AssistantLiveState(error: '连接失败')), PetMood.alert);
  });

  test('uses the latest caption window and detects English responses', () {
    expect(liveCaptionMood('warning ${'x' * 240} success, done'), PetMood.happy);
    expect(liveCaptionMood('That is dangerous and cannot continue'), PetMood.alert);
    expect(liveCaptionMood('Can you continue?'), PetMood.curious);
  });
}
