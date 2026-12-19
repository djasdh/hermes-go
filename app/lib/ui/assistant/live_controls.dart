import 'dart:async';

import 'package:flutter/material.dart';

import 'live_binding.dart';
import 'assistant_live_state.dart';

/// 两个入口共用状态、字幕与通话操作，独立页面沿用首页的玻璃卡片。
class LiveControls extends StatelessWidget {
  const LiveControls({super.key, required this.live, this.standalone = false});

  final LiveBinding live;
  final bool standalone;

  @override
  Widget build(BuildContext context) => ListenableBuilder(listenable: live, builder: (context, _) => _panel(context));

  Widget _panel(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final state = live.state;
    final status = state.status;
    final active = state.active;
    final error = live.error;
    final showRetry = !active && error != null && error.isNotEmpty;
    final content = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: standalone ? CrossAxisAlignment.center : CrossAxisAlignment.start,
      children: [
        Row(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            if (!standalone) ...[
              Icon(Icons.graphic_eq, size: 18, color: active ? scheme.primary : scheme.onSurfaceVariant),
              const SizedBox(width: 6),
              const Text('Live', style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700)),
              const SizedBox(width: 8),
            ],
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
              decoration: BoxDecoration(
                color: active ? scheme.primaryContainer : scheme.surfaceContainerHigh,
                borderRadius: BorderRadius.circular(8),
              ),
              child: Text(
                status.label,
                key: const ValueKey('assistant-live-status'),
                style: TextStyle(
                  fontSize: 11.5,
                  fontWeight: FontWeight.w600,
                  color: active ? scheme.onPrimaryContainer : scheme.onSurfaceVariant,
                ),
              ),
            ),
            if (state.muted) ...[
              const SizedBox(width: 6),
              Text('已静音', style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
            ],
            if (!standalone) const Spacer(),
            if (live.busy) const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
          ],
        ),
        if (state.caption.isNotEmpty) ...[
          const SizedBox(height: 8),
          ConstrainedBox(
            constraints: const BoxConstraints(maxHeight: 84),
            child: SingleChildScrollView(
              child: Text(
                state.caption,
                key: const ValueKey('assistant-live-caption'),
                style: TextStyle(fontSize: 12.5, height: 1.4, color: scheme.onSurface),
              ),
            ),
          ),
        ],
        if (error != null && error.isNotEmpty) ...[
          const SizedBox(height: 8),
          Text(
            error,
            key: const ValueKey('assistant-live-error'),
            style: TextStyle(fontSize: 12, color: scheme.error, height: 1.35),
          ),
        ],
        const SizedBox(height: 8),
        if (!active)
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            alignment: WrapAlignment.center,
            spacing: 10,
            children: [
              Tooltip(
                message: showRetry ? '重试 Live' : '开始 Live',
                child: FilledButton.icon(
                  key: const ValueKey('assistant-live-start'),
                  onPressed: live.busy ? null : () => unawaited(live.start()),
                  icon: Icon(showRetry ? Icons.refresh_rounded : Icons.mic_none_rounded, size: 18),
                  label: Text(showRetry ? '重试' : '开始 Live'),
                ),
              ),
              if (!standalone) Text('后台保持通话', style: TextStyle(fontSize: 11, color: scheme.onSurfaceVariant)),
            ],
          )
        else
          Wrap(
            alignment: WrapAlignment.center,
            spacing: 8,
            runSpacing: 6,
            children: [
              if (state.screenMode != 'off')
                OutlinedButton.icon(
                  key: const ValueKey('assistant-live-watch'),
                  onPressed: live.busy || state.videoPending || status == AssistantLiveStatus.connecting
                      ? null
                      : () => unawaited(live.toggleWatch()),
                  icon: Icon(state.watching ? Icons.stop_screen_share : Icons.screen_share, size: 17),
                  label: Text(
                    state.watching
                        ? '停止共享'
                        : state.screenMode == 'video'
                        ? '共享屏幕'
                        : '连续截图（约 2 秒）',
                  ),
                ),
              OutlinedButton.icon(
                key: const ValueKey('assistant-live-mute'),
                onPressed: live.busy ? null : () => unawaited(live.toggleMute()),
                icon: Icon(state.muted ? Icons.mic_off_rounded : Icons.mic_rounded, size: 17),
                label: Text(state.muted ? '取消静音' : '静音'),
              ),
              OutlinedButton.icon(
                key: const ValueKey('assistant-live-stop-turn'),
                onPressed: live.busy ? null : () => unawaited(live.stopTurn()),
                icon: const Icon(Icons.stop_circle_outlined, size: 17),
                label: const Text('立即回答'),
              ),
              FilledButton.tonalIcon(
                key: const ValueKey('assistant-live-end'),
                onPressed: live.busy ? null : () => unawaited(live.end()),
                icon: const Icon(Icons.call_end_rounded, size: 17),
                label: const Text('结束 Live'),
              ),
            ],
          ),
      ],
    );
    if (standalone) return content;
    return Container(
      key: const ValueKey('assistant-live-panel'),
      margin: const EdgeInsets.fromLTRB(16, 4, 16, 8),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: scheme.outlineVariant),
      ),
      child: content,
    );
  }
}
