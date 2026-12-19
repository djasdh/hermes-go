import 'dart:async';

import 'package:flutter/material.dart';

import 'offline_index_page.dart';
import 'offline_models_page.dart';
import 'offline_permissions_page.dart';
import 'offline_storage_page.dart';

/// 设置弹层中的「离线」标签：集中进入模型、权限、索引与存储四个能力页面。
class OfflineSettingsPanel extends StatelessWidget {
  const OfflineSettingsPanel({super.key});

  void _open(BuildContext context, Widget page) {
    unawaited(Navigator.of(context).push<void>(MaterialPageRoute<void>(builder: (_) => page)));
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    Widget entry({
      required Key key,
      required IconData icon,
      required String title,
      required String subtitle,
      required Widget page,
    }) {
      return ListTile(
        key: key,
        contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 2),
        leading: Container(
          width: 38,
          height: 38,
          decoration: BoxDecoration(color: scheme.primaryContainer, borderRadius: BorderRadius.circular(12)),
          child: Icon(icon, size: 20, color: scheme.onPrimaryContainer),
        ),
        title: Text(title, style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600)),
        subtitle: Text(subtitle, style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
        trailing: Icon(Icons.chevron_right_rounded, color: scheme.onSurfaceVariant),
        onTap: () => _open(context, page),
      );
    }

    return ListView(
      padding: const EdgeInsets.fromLTRB(14, 10, 14, 22),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 0, 4, 10),
          child: Text(
            '本机离线能力',
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              color: scheme.onSurfaceVariant,
              letterSpacing: 0.4,
            ),
          ),
        ),
        Card(
          elevation: 0,
          margin: EdgeInsets.zero,
          color: scheme.surfaceContainerLow,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(16),
            side: BorderSide(color: scheme.outlineVariant),
          ),
          clipBehavior: Clip.antiAlias,
          child: Column(
            children: [
              entry(
                key: const ValueKey('offline_entry_models'),
                icon: Icons.memory_rounded,
                title: '离线模型',
                subtitle: '嵌入模型与 Gemma 4 E2B IT 视觉模型的下载、导入和校验',
                page: const OfflineModelsPage(),
              ),
              const Divider(height: 1),
              entry(
                key: const ValueKey('offline_entry_permissions'),
                icon: Icons.fact_check_outlined,
                title: '来源权限',
                subtitle: '图片、视频、音频、联系人、日历与通知授权状态',
                page: const OfflinePermissionsPage(),
              ),
              const Divider(height: 1),
              entry(
                key: const ValueKey('offline_entry_index'),
                icon: Icons.manage_search_rounded,
                title: '检索索引',
                subtitle: '后台索引进度、来源开关、策略与失败记录',
                page: const OfflineIndexPage(),
              ),
              const Divider(height: 1),
              entry(
                key: const ValueKey('offline_entry_storage'),
                icon: Icons.storage_rounded,
                title: '本地存储',
                subtitle: '查看各分类占用并定向清理可回收数据',
                page: const OfflineStoragePage(),
              ),
            ],
          ),
        ),
      ],
    );
  }
}
