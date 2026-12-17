import 'package:flutter/material.dart';

import 'hermes_chat_page.dart';

/// hermes-go 的主界面：唯一的 Hermes 会话首页。
///
/// 空态是带浅蓝凝胶宠物的欢迎屏，底部胶囊输入条直接对话；发送后在同一页进入
/// 消息流。历史、设置、模型、运行时与手机操控都收在顶栏「⋯」菜单里，不再有
/// 单独的宠物页或底部标签栏。
class HermesHomePage extends StatelessWidget {
  const HermesHomePage({super.key});

  @override
  Widget build(BuildContext context) => const HermesChatPage();
}
