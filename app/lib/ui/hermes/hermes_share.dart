import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../runtime/hermes_chat_controller.dart';

const MethodChannel _appChannel = MethodChannel('hermes/app');

/// Opens the Android share sheet with plain text (falling back to the
/// clipboard when the native channel is unavailable).
Future<bool> sharePlainText({required String subject, required String text, String chooserTitle = '分享'}) async {
  if (text.isEmpty) return false;
  try {
    final ok = await _appChannel.invokeMethod<bool>('shareText', {
      'subject': subject,
      'text': text,
      'chooserTitle': chooserTitle,
    });
    return ok == true;
  } on PlatformException {
    return false;
  } on MissingPluginException {
    return false;
  } catch (_) {
    return false;
  }
}

/// Exports [sessionId] as Markdown and opens the system share sheet; copies
/// the rendered content to the clipboard if sharing is unavailable.
Future<void> shareSessionExport(
  BuildContext context,
  HermesChatController controller, {
  required String sessionId,
  String? title,
}) async {
  final exported = await controller.exportSession(sessionId);
  if (!context.mounted) return;
  final messenger = ScaffoldMessenger.of(context);
  if (exported == null) {
    final message = controller.sessionActionError ?? '导出会话失败';
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(SnackBar(content: Text(message)));
    return;
  }
  final shared = await sharePlainText(
    subject: exported.filename,
    text: exported.content,
    chooserTitle: title == null || title.trim().isEmpty ? '分享会话' : '分享会话：${title.trim()}',
  );
  if (shared || !context.mounted) return;
  await Clipboard.setData(ClipboardData(text: exported.content));
  if (!context.mounted) return;
  messenger.hideCurrentSnackBar();
  messenger.showSnackBar(SnackBar(content: Text('分享面板不可用，已复制 ${exported.filename} 内容')));
}
