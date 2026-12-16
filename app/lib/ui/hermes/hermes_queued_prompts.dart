import 'dart:async';

import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';

/// Horizontal strip of prompts accepted by the current session's durable queue
/// while a turn is still running.
class HermesQueuedPromptsStrip extends StatelessWidget {
  const HermesQueuedPromptsStrip({super.key, required this.controller});

  final HermesChatController controller;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final prompts = controller.queuedPrompts;
    if (prompts.isEmpty) return const SizedBox.shrink();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Padding(
          padding: const EdgeInsets.only(left: 4, bottom: 6),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.schedule_send, size: 15, color: scheme.onSurfaceVariant),
              const SizedBox(width: 4),
              Text('排队中 · ${prompts.length} 条', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
            ],
          ),
        ),
        SizedBox(
          height: 40,
          child: ListView.separated(
            scrollDirection: Axis.horizontal,
            itemCount: prompts.length,
            separatorBuilder: (_, _) => const SizedBox(width: 8),
            itemBuilder: (context, index) {
              final prompt = prompts[index];
              return _QueuedPromptChip(
                key: ValueKey<String>('queued-prompt-${prompt.admissionId}'),
                prompt: prompt,
                cancelling: controller.isCancellingQueued(prompt.admissionId),
                onCancel: () => unawaited(controller.cancelQueuedPrompt(prompt)),
              );
            },
          ),
        ),
      ],
    );
  }
}

class _QueuedPromptChip extends StatelessWidget {
  const _QueuedPromptChip({super.key, required this.prompt, required this.cancelling, required this.onCancel});

  final HermesQueuedPrompt prompt;
  final bool cancelling;
  final VoidCallback onCancel;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Material(
      color: scheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: scheme.outlineVariant),
      ),
      clipBehavior: Clip.antiAlias,
      child: Padding(
        padding: const EdgeInsets.only(left: 12, right: 4),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 200),
              child: Text(
                prompt.displayText,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 12.5, color: scheme.onSurface),
              ),
            ),
            const SizedBox(width: 4),
            if (cancelling)
              Padding(
                padding: const EdgeInsets.all(6),
                child: SizedBox(
                  width: 14,
                  height: 14,
                  child: CircularProgressIndicator(strokeWidth: 2, color: scheme.primary),
                ),
              )
            else
              Tooltip(
                message: '取消排队',
                child: Semantics(
                  button: true,
                  label: '取消排队',
                  child: InkWell(
                    onTap: onCancel,
                    customBorder: const CircleBorder(),
                    child: SizedBox(
                      width: 28,
                      height: 28,
                      child: Icon(Icons.close, size: 16, color: scheme.onSurfaceVariant),
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}
