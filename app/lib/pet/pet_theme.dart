import 'package:flutter/painting.dart';

/// Hermes 蓝色吉祥物的情绪 / 动作状态。
///
/// 公开状态由父级通过 [PetController.setAmbient] / [PetController.flashMood]
/// 以及 [MiniPetAvatar.mood] 传入；后半部分是控制器内部也会用到的动作：
/// - [sleeping]：长闲置后的休眠闭眼；
/// - [poked]：单击被戳时的压缩回弹；
/// - [lookAround]：张望六方向巡视（curious 为疑惑歪头）；
/// - [spin]：Chat 初始化 / 加载时的原地自转（[loading] 保留给 Live）。
enum PetMood {
  idle,
  thinking,
  listening,
  speaking,
  loading,
  happy,
  curious,
  alert,
  completed,
  goodbye,
  wake,
  tool,
  agents,
  sleeping,
  poked,
  lookAround,
  spin,
}

/// 状态的中英文名称，用于无障碍描述与调试。
extension PetMoodLabel on PetMood {
  String get zh => switch (this) {
    PetMood.idle => '待机',
    PetMood.thinking => '思考',
    PetMood.listening => '倾听',
    PetMood.speaking => '说话',
    PetMood.loading => '加载',
    PetMood.happy => '开心',
    PetMood.curious => '疑惑',
    PetMood.alert => '出错',
    PetMood.completed => '完成',
    PetMood.goodbye => '告别',
    PetMood.wake => '唤醒',
    PetMood.tool => '工具',
    PetMood.agents => '多子代理',
    PetMood.sleeping => '休眠',
    PetMood.poked => '被戳',
    PetMood.lookAround => '张望',
    PetMood.spin => '转圈',
  };

  String get en => switch (this) {
    PetMood.idle => 'IDLE',
    PetMood.thinking => 'THINKING',
    PetMood.listening => 'LISTENING',
    PetMood.speaking => 'SPEAKING',
    PetMood.loading => 'LOADING',
    PetMood.happy => 'HAPPY',
    PetMood.curious => 'CURIOUS',
    PetMood.alert => 'ALERT',
    PetMood.completed => 'COMPLETED',
    PetMood.goodbye => 'GOODBYE',
    PetMood.wake => 'WAKE',
    PetMood.tool => 'TOOL',
    PetMood.agents => 'AGENTS',
    PetMood.sleeping => 'SLEEPING',
    PetMood.poked => 'POKED',
    PetMood.lookAround => 'LOOK AROUND',
    PetMood.spin => 'SPINNING',
  };
}

/// 蓝色吉祥物的固定配色，全部取自设计稿 keyframes。
abstract final class PetColors {
  /// 身体径向渐变：中心亮蓝。
  static const Color bodyCore = Color(0xFF0000F2);

  /// 身体径向渐变：边缘深蓝。
  static const Color bodyEdge = Color(0xFF00008C);

  /// 眼睛与高光：纯白。
  static const Color eye = Color(0xFFFFFFFF);

  /// 庆祝时四角的黄色圆点。
  static const Color spark = Color(0xFFFFC857);

  /// 出错 / 失败徽标使用的警示红。
  static const Color danger = Color(0xFFE5484D);

  /// 工具徽标里的深色线条。
  static const Color badgeInk = Color(0xFF101C4A);
}

/// 顶栏 63×63 小宠物徽标的工具分类。
enum MiniPetToolKind { generic, phone, search, terminal }

/// 把任意工具名归入四种可绘制的徽标类别。
MiniPetToolKind miniPetToolKindFor(String? toolName) {
  final name = (toolName ?? '').trim().toLowerCase();
  if (name.isEmpty) return MiniPetToolKind.generic;
  if (name.contains('phone') || name.contains('android')) return MiniPetToolKind.phone;
  if (name.contains('search') ||
      name.contains('web') ||
      name.contains('browser') ||
      name.contains('fetch') ||
      name.contains('http') ||
      name.contains('url')) {
    return MiniPetToolKind.search;
  }
  if (name.contains('terminal') ||
      name.contains('shell') ||
      name.contains('bash') ||
      name.contains('command') ||
      name.contains('exec') ||
      name.contains('code')) {
    return MiniPetToolKind.terminal;
  }
  return MiniPetToolKind.generic;
}
