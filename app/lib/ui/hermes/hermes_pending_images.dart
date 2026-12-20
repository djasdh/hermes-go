import 'package:flutter/material.dart';

import '../../runtime/hermes_chat_controller.dart';

/// Horizontal tray of images picked on the phone and waiting to be sent
/// together with the next chat message.
class HermesPendingImagesStrip extends StatelessWidget {
  const HermesPendingImagesStrip({super.key, required this.controller});

  final HermesChatController controller;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final images = controller.pendingImages;
    if (images.isEmpty) return const SizedBox.shrink();
    final sending = controller.sendingImages;
    final columns = images.length <= 1
        ? 1
        : images.length <= 4
        ? 2
        : 3;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Padding(
          padding: const EdgeInsets.only(left: 4, bottom: 6),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.image_outlined, size: 15, color: scheme.onSurfaceVariant),
              const SizedBox(width: 4),
              Text(
                sending
                    ? '正在上传 ${images.length} 张图片…'
                    : '待发送图片 · ${images.length}/${HermesChatController.maxPendingImages}',
                style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
              ),
            ],
          ),
        ),
        GridView.builder(
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: columns,
            crossAxisSpacing: 8,
            mainAxisSpacing: 8,
            mainAxisExtent: 72,
          ),
          itemCount: images.length,
          itemBuilder: (context, index) {
            final image = images[index];
            return _PendingImageTile(
              key: ValueKey<String>('pending-image-${image.id}'),
              image: image,
              sending: sending,
              onRemove: sending ? null : () => controller.removePendingImage(image.id),
            );
          },
        ),
      ],
    );
  }
}

class _PendingImageTile extends StatelessWidget {
  const _PendingImageTile({super.key, required this.image, required this.sending, required this.onRemove});

  final HermesPendingImage image;
  final bool sending;
  final VoidCallback? onRemove;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: image.name,
      child: Semantics(
        image: true,
        label: '待发送图片 ${image.name}',
        child: SizedBox(
          width: 72,
          height: 72,
          child: Stack(
            fit: StackFit.expand,
            children: [
              ClipRRect(
                borderRadius: BorderRadius.circular(14),
                child: Image.memory(
                  image.bytes,
                  fit: BoxFit.cover,
                  gaplessPlayback: true,
                  errorBuilder: (_, _, _) => ColoredBox(
                    color: scheme.surfaceContainerHighest,
                    child: Icon(Icons.broken_image_outlined, color: scheme.onSurfaceVariant),
                  ),
                ),
              ),
              if (sending)
                ClipRRect(
                  borderRadius: BorderRadius.circular(14),
                  child: ColoredBox(
                    color: Colors.black.withValues(alpha: 0.42),
                    child: const Center(
                      child: SizedBox(
                        width: 20,
                        height: 20,
                        child: CircularProgressIndicator(strokeWidth: 2, color: Colors.white),
                      ),
                    ),
                  ),
                )
              else
                Positioned(
                  top: 2,
                  right: 2,
                  child: Tooltip(
                    message: '移除图片',
                    child: Semantics(
                      button: true,
                      label: '移除图片',
                      child: InkWell(
                        onTap: onRemove,
                        customBorder: const CircleBorder(),
                        child: Container(
                          width: 24,
                          height: 24,
                          decoration: BoxDecoration(
                            color: scheme.surface.withValues(alpha: 0.92),
                            shape: BoxShape.circle,
                            border: Border.all(color: scheme.outlineVariant),
                          ),
                          child: Icon(Icons.close, size: 15, color: scheme.onSurface),
                        ),
                      ),
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}
