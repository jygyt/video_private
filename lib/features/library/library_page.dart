import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../nas/nas_controller.dart';
import '../nas/nas_service.dart';
import '../vault/vault_controller.dart';
import 'library.dart';

enum _HomeTab { local, vault, nas }

class LibraryPage extends ConsumerStatefulWidget {
  const LibraryPage({super.key});
  @override
  ConsumerState<LibraryPage> createState() => _LibraryPageState();
}

class _LibraryPageState extends ConsumerState<LibraryPage> {
  bool _picking = false;
  _HomeTab _tab = _HomeTab.local;

  Future<void> _pick({bool all = false}) async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final files = await ref
          .read(authProvider.notifier)
          .runWithSystemPicker(
            () => ref.read(storageProvider).pick(all: all),
          );
      if (!mounted || files.isEmpty) return;
      ref.read(libraryProvider.notifier).add(files);
      if (files.length == 1) context.push('/play', extra: files.single);
    } on PlatformException {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('无法读取所选文件，请重新选择本机视频。')),
        );
      }
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  Future<void> _importToVault({bool all = false}) async {
    try {
      final item = await ref
          .read(vaultProvider.notifier)
          .importCopyOnly(all: all);
      if (!mounted || item == null) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(
          const SnackBar(content: Text('已完成加密复制入库与全量校验（原片已保留）。')),
        );
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('加密导入失败，原片未被修改。')),
        );
      }
    }
  }

  Future<void> _resolvePicker(
    PickerRecovery recovery, {
    required bool ignore,
  }) async {
    final resume = !ignore && recovery.canResume;
    if (!ignore) setState(() => _tab = _HomeTab.vault);
    try {
      final imported = await ref
          .read(vaultProvider.notifier)
          .resolvePickerRecovery(recovery, resume: resume);
      if (!mounted || imported == null || ignore) return;
      if (!resume) {
        context.push('/folders');
        return;
      }
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(
          SnackBar(
            content: Text(imported ? '已加密复制到私密库，原片已保留。' : '此视频已在私密库中，已跳过重复导入。'),
          ),
        );
    } catch (e) {
      if (!mounted) return;
      final message = e is VaultException && e.code == 'unreadable'
          ? '文件无法读取或授权已失效，请重新选择。'
          : '上次的导入未能继续，原片已保留，请重新选择。';
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(message)));
    }
  }

  Widget _pickerNotice(PickerRecovery recovery, bool busy) {
    return Container(
      key: const Key('picker_recovery'),
      margin: const EdgeInsets.only(top: 12),
      padding: const EdgeInsets.fromLTRB(16, 14, 12, 10),
      decoration: BoxDecoration(
        color: const Color(0xff182b2b),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            recovery.canResume
                ? '上次选中的视频尚未导入。继续后会加密复制到当前私密库，保留原片。'
                : '上次选择文件时中断了。可以在应用内按文件夹重新选择视频。',
          ),
          const SizedBox(height: 8),
          Row(
            mainAxisAlignment: MainAxisAlignment.end,
            children: [
              TextButton(
                onPressed: busy
                    ? null
                    : () => _resolvePicker(recovery, ignore: true),
                child: const Text('忽略'),
              ),
              const SizedBox(width: 8),
              FilledButton(
                onPressed: busy
                    ? null
                    : () => _resolvePicker(recovery, ignore: false),
                child: Text(recovery.canResume ? '继续导入' : '重新选择'),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Future<void> _playVaultItem(VaultItem item) async {
    try {
      final video = await ref
          .read(vaultProvider.notifier)
          .openPrivatePlayback(item);
      if (!mounted || video == null) return;
      context.push('/play', extra: video);
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('无法打开私密视频，请重新解锁后重试。')),
        );
      }
    }
  }

  Future<void> _exportVaultItem(VaultItem item) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('解密导出视频'),
        content: Text(
          '将把「${item.name}」以明文形式导出到所选位置，库内密文仍会保留。部分存储位置不支持回读校验或自动清理。如果中断，请检查目标位置并删除残留文件。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            key: const Key('confirm_export_submit'),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('选择导出位置'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    try {
      final res = await ref.read(vaultProvider.notifier).exportDecrypted(item);
      if (!mounted || res == null) return;
      final msg = res.readbackVerified
          ? '解密导出完成，回读 SHA-256 校验一致。'
          : '解密导出完成（目标存储不支持回读核验，请自行确认）。';
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(msg)));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('解密导出失败或已取消，未完整写入的文件已尝试清理。')),
        );
      }
    }
  }

  Future<void> _deleteOriginal(VaultItem item) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('安全永久删除原片'),
        content: Text(
          '删除前会再次全量复核库内密文与原文件 SHA-256 一致性。\n\n'
          '确认后将永久删除手机原文件「${item.name}」（不进系统相册回收站，操作不可撤销）。请确认你已了解单机私密库的防丢风险。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('保留原片'),
          ),
          FilledButton(
            key: const Key('confirm_delete_original_submit'),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认永久删除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    try {
      final outcome = await ref
          .read(vaultProvider.notifier)
          .deleteOriginalVerified(item);
      if (!mounted || outcome == null) return;
      final msg = switch (outcome.deleteStatus) {
        'DELETED' =>
          outcome.reason == 'deleted_vendor_recycle_shadow'
              ? '原片已移出原路径，但检测到系统生成了防误删影子文件（如 .hwbk），请前往系统「文件管理 / 图库 → 最近删除」彻底清空。'
              : outcome.indexStatus == 'SYNCED'
              ? '原片已永久删除，系统媒体索引已同步。'
              : '原片已永久删除（系统索引状态：${outcome.indexStatus}）。',
        'NOT_SUPPORTED' => '该来源不支持应用删除，原片已保留，请在原应用中清理。',
        'UNKNOWN' => '删除请求已提交但结果待核对，请稍后在设置页核对状态。',
        _ => switch (outcome.reason) {
          'source_mismatch' => '原片已保留：检测到原文件已变化，已阻止删除。',
          'vault_copy_invalid' => '原片已保留：库内密文复核未通过，已阻止删除。',
          'user_cancelled' => '原片已保留：你已取消系统删除确认。',
          _ => '原片已保留：未能完成删除确认。',
        },
      };
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(msg)));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('原片删除检查异常，原片已保留。')));
      }
    }
  }

  Future<void> _importSharedVideos() async {
    try {
      final summary = await ref
          .read(authProvider.notifier)
          .importPendingShares();
      if (!mounted || summary == null) return;
      await ref.read(vaultProvider.notifier).refresh();
      if (!mounted) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(
          SnackBar(
            content: Text(
              '外部分享处理完成：已入库 ${summary.imported} 项'
              '${summary.skipped > 0 ? ' · 跳过重复 ${summary.skipped} 项' : ''}'
              '${summary.failed > 0 ? ' · 失败 ${summary.failed} 项' : ''}（仅复制，请在原应用清理原件）',
            ),
          ),
        );
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('外部分享视频导入失败。')));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final files = ref.watch(libraryProvider);
    final library = ref.read(libraryProvider.notifier);
    final vault = ref.watch(vaultProvider);
    final nas = ref.watch(nasProvider);
    final pendingShares = ref.watch(
      authProvider.select((s) => s.pendingShareCount),
    );
    final accent = Theme.of(context).colorScheme.primary;
    return Scaffold(
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 700),
            child: CustomScrollView(
              slivers: [
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(24, 24, 24, 0),
                  sliver: SliverToBoxAdapter(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Row(
                          children: [
                            Icon(
                              Icons.play_circle_fill_rounded,
                              color: accent,
                              size: 32,
                            ),
                            const SizedBox(width: 9),
                            const Expanded(
                              child: FittedBox(
                                fit: BoxFit.scaleDown,
                                alignment: Alignment.centerLeft,
                                child: Text(
                                  'Video Private',
                                  style: TextStyle(
                                    fontSize: 21,
                                    fontWeight: FontWeight.w700,
                                    letterSpacing: -0.6,
                                  ),
                                ),
                              ),
                            ),
                            IconButton(
                              tooltip: '安全与设置',
                              icon: const Icon(Icons.settings_outlined),
                              onPressed: () => context.push('/settings'),
                            ),
                            IconButton(
                              tooltip: '立即锁定',
                              icon: const Icon(Icons.lock_outline_rounded),
                              onPressed: () =>
                                  ref.read(authProvider.notifier).lockNow(),
                            ),
                            IconButton(
                              tooltip: '使用说明',
                              icon: const Icon(Icons.info_outline_rounded),
                              onPressed: () => showDialog<void>(
                                context: context,
                                builder: (context) => AlertDialog(
                                  title: const Text('私密库与本地播放'),
                                  content: const Text(
                                    '按文件夹选择视频可以直接在应用内播放或加密复制。全盘扫描可查找浏览器下载和 M3U8 缓存。两种方式都需要全文件访问权限，也可以使用系统选择器单独授权。\n\n默认保留原片。永久删除需单独确认并通过校验。',
                                  ),
                                  actions: [
                                    TextButton(
                                      onPressed: () => Navigator.pop(context),
                                      child: const Text('知道了'),
                                    ),
                                  ],
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 16),
                        SegmentedButton<_HomeTab>(
                          segments: [
                            const ButtonSegment<_HomeTab>(
                              value: _HomeTab.local,
                              icon: Icon(Icons.folder_open_rounded),
                              label: Text('普通本地'),
                            ),
                            ButtonSegment<_HomeTab>(
                              value: _HomeTab.vault,
                              icon: const Icon(Icons.shield_outlined),
                              label: Text(
                                vault.items.isEmpty
                                    ? '私密库'
                                    : '私密库 (${vault.items.length})',
                              ),
                            ),
                            const ButtonSegment<_HomeTab>(
                              value: _HomeTab.nas,
                              icon: Icon(Icons.dns_outlined),
                              label: Text('NAS'),
                            ),
                          ],
                          selected: {_tab},
                          onSelectionChanged: (selected) {
                            setState(() => _tab = selected.first);
                            if (_tab == _HomeTab.vault) {
                              ref.read(vaultProvider.notifier).refresh();
                            } else if (_tab == _HomeTab.nas) {
                              ref.read(nasProvider.notifier).refresh();
                            }
                          },
                        ),
                        if (vault.pickerRecovery case final recovery?)
                          _pickerNotice(recovery, vault.busyMessage != null),
                        if (pendingShares > 0) ...[
                          const SizedBox(height: 12),
                          Container(
                            padding: const EdgeInsets.all(12),
                            decoration: BoxDecoration(
                              color: const Color(0xff182b2b),
                              borderRadius: BorderRadius.circular(12),
                              border: Border.all(color: accent.withAlpha(90)),
                            ),
                            child: Row(
                              children: [
                                Icon(Icons.share_rounded, color: accent),
                                const SizedBox(width: 10),
                                Expanded(
                                  child: Text(
                                    '收到 $pendingShares 个外部分享视频（仅复制入库）',
                                    style: const TextStyle(fontSize: 13),
                                  ),
                                ),
                                TextButton(
                                  onPressed: () => ref
                                      .read(authProvider.notifier)
                                      .dismissPendingShares(),
                                  child: const Text('忽略'),
                                ),
                                FilledButton(
                                  key: const Key('import_shared_videos_btn'),
                                  onPressed: _importSharedVideos,
                                  child: const Text('导入'),
                                ),
                              ],
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                ),
                if (_tab == _HomeTab.local)
                  ..._buildLocalSlivers(files, library, accent)
                else if (_tab == _HomeTab.vault)
                  ..._buildVaultSlivers(vault, accent)
                else
                  ..._buildNasSlivers(nas, accent),
              ],
            ),
          ),
        ),
      ),
    );
  }

  List<Widget> _buildLocalSlivers(
    List<LocalVideo> files,
    Library library,
    Color accent,
  ) {
    if (files.isEmpty) {
      return [
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 28),
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                const SizedBox(
                  width: 300,
                  height: 185,
                  child: CustomPaint(painter: _FilmArt()),
                ),
                const SizedBox(height: 28),
                const Text(
                  '播放本地视频',
                  textAlign: TextAlign.center,
                  style: TextStyle(fontSize: 28, fontWeight: FontWeight.w700),
                ),
                const SizedBox(height: 12),
                const Text(
                  '选择一个视频直接播放，或多选建立播放列表。\n仅读取所选文件，不会更改原片。',
                  textAlign: TextAlign.center,
                  style: TextStyle(color: Color(0xffa1a9b3), height: 1.75),
                ),
                const SizedBox(height: 36),
                _actions(),
              ],
            ),
          ),
        ),
      ];
    }
    return [
      SliverPadding(
        padding: const EdgeInsets.fromLTRB(24, 24, 12, 10),
        sliver: SliverToBoxAdapter(
          child: Row(
            children: [
              Text(
                '播放列表  ${files.length}',
                style: const TextStyle(
                  fontSize: 22,
                  fontWeight: FontWeight.bold,
                ),
              ),
              const Spacer(),
              TextButton(
                onPressed: library.clear,
                child: const Text('清空列表'),
              ),
            ],
          ),
        ),
      ),
      SliverList.builder(
        itemCount: files.length,
        itemBuilder: (context, index) {
          final file = files[index];
          final position = library.resume(file);
          return ListTile(
            contentPadding: const EdgeInsets.symmetric(
              horizontal: 24,
              vertical: 6,
            ),
            leading: CircleAvatar(
              backgroundColor: const Color(0xff182b2b),
              child: Icon(Icons.play_arrow_rounded, color: accent),
            ),
            title: Text(
              file.name,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
            ),
            subtitle: Text(
              [
                if (file.details.isNotEmpty) file.details,
                if (position > Duration.zero) '继续播放 ${clock(position)}',
              ].join('   ·   '),
            ),
            onTap: () => context.push('/play', extra: file),
          );
        },
      ),
      SliverPadding(
        padding: const EdgeInsets.fromLTRB(24, 28, 24, 12),
        sliver: SliverToBoxAdapter(child: Center(child: _actions())),
      ),
    ];
  }

  List<Widget> _buildVaultSlivers(VaultState vault, Color accent) {
    final busy = vault.busyMessage != null;
    return [
      SliverPadding(
        padding: const EdgeInsets.fromLTRB(24, 20, 24, 8),
        sliver: SliverToBoxAdapter(
          child: Container(
            padding: const EdgeInsets.all(14),
            decoration: BoxDecoration(
              color: const Color(0xff171b21),
              borderRadius: BorderRadius.circular(12),
              border: Border.all(color: Colors.white12),
            ),
            child: Row(
              children: [
                Icon(Icons.verified_user_outlined, color: accent, size: 22),
                const SizedBox(width: 12),
                const Expanded(
                  child: Text(
                    '默认仅复制加密入库 · 内存流式解密播放 · 校验后可按条目手动永久删原片',
                    style: TextStyle(fontSize: 13, color: Color(0xffcfd6df)),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
      if (busy)
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(24, 8, 24, 8),
          sliver: SliverToBoxAdapter(
            child: Row(
              children: [
                const SizedBox(
                  width: 18,
                  height: 18,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Text(
                    vault.busyMessage!,
                    style: const TextStyle(color: Color(0xffa5efd7)),
                  ),
                ),
              ],
            ),
          ),
        ),
      if (vault.loading && vault.items.isEmpty)
        const SliverFillRemaining(
          hasScrollBody: false,
          child: Center(child: CircularProgressIndicator()),
        )
      else if (vault.items.isEmpty)
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 28),
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Icon(Icons.lock_rounded, size: 56, color: accent),
                const SizedBox(height: 18),
                const Text(
                  '私密库为空',
                  style: TextStyle(fontSize: 24, fontWeight: FontWeight.w700),
                ),
                const SizedBox(height: 10),
                const Text(
                  '选择一个本地视频分块加密为 .vpriv 存入应用内部沙盒。\n其他应用、系统相册与 USB 均无法扫描。',
                  textAlign: TextAlign.center,
                  style: TextStyle(color: Color(0xffa1a9b3), height: 1.65),
                ),
                const SizedBox(height: 28),
                _vaultActions(busy),
              ],
            ),
          ),
        )
      else ...[
        SliverList.builder(
          itemCount: vault.items.length,
          itemBuilder: (context, index) {
            final item = vault.items[index];
            final thumbBytes = vault.thumbnails[item.id];
            return ListTile(
              contentPadding: const EdgeInsets.symmetric(
                horizontal: 24,
                vertical: 6,
              ),
              leading: ClipRRect(
                borderRadius: BorderRadius.circular(8),
                child: SizedBox(
                  width: 56,
                  height: 40,
                  child: thumbBytes != null
                      ? Image.memory(
                          thumbBytes,
                          fit: BoxFit.cover,
                          errorBuilder: (_, _, _) => ColoredBox(
                            color: const Color(0xff182b2b),
                            child: Icon(Icons.lock_rounded, color: accent),
                          ),
                        )
                      : ColoredBox(
                          color: const Color(0xff182b2b),
                          child: Icon(Icons.lock_rounded, color: accent),
                        ),
                ),
              ),
              title: Text(
                item.name,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
              ),
              subtitle: Text(item.details),
              trailing: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (item.canDeleteOriginal)
                    IconButton(
                      tooltip: '安全删除原片',
                      icon: const Icon(Icons.delete_outline_rounded),
                      onPressed: busy ? null : () => _deleteOriginal(item),
                    ),
                  IconButton(
                    tooltip: '解密导出',
                    icon: const Icon(Icons.ios_share_rounded),
                    onPressed: busy ? null : () => _exportVaultItem(item),
                  ),
                ],
              ),
              onTap: busy ? null : () => _playVaultItem(item),
            );
          },
        ),
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(24, 24, 24, 16),
          sliver: SliverToBoxAdapter(child: Center(child: _vaultActions(busy))),
        ),
      ],
    ];
  }

  Future<void> _showAddNasDialog() async {
    final added = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (_) => const _NasServerDialog(),
    );
    if (added == true && mounted) {
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(const SnackBar(content: Text('NAS 站点已加密保存至当前空间。')));
    }
  }

  List<Widget> _buildNasSlivers(NasState nas, Color accent) {
    return [
      SliverPadding(
        padding: const EdgeInsets.fromLTRB(24, 20, 24, 8),
        sliver: SliverToBoxAdapter(
          child: Container(
            padding: const EdgeInsets.all(14),
            decoration: BoxDecoration(
              color: const Color(0xff171b21),
              borderRadius: BorderRadius.circular(12),
              border: Border.all(color: Colors.white12),
            ),
            child: Row(
              children: [
                Icon(Icons.dns_outlined, color: accent, size: 22),
                const SizedBox(width: 12),
                const Expanded(
                  child: Text(
                    'WebDAV / SMB v2/v3 只读流式播放 · 16 MiB 有界缓冲 · 按空间加密隔离',
                    style: TextStyle(fontSize: 13, color: Color(0xffcfd6df)),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
      if (nas.loading && nas.servers.isEmpty)
        const SliverFillRemaining(
          hasScrollBody: false,
          child: Center(child: CircularProgressIndicator()),
        )
      else if (nas.servers.isEmpty)
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 28),
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Icon(Icons.cloud_outlined, size: 56, color: accent),
                const SizedBox(height: 16),
                const Text(
                  '连接局域网 / NAS 片库',
                  style: TextStyle(fontSize: 22, fontWeight: FontWeight.w700),
                ),
                const SizedBox(height: 10),
                const Text(
                  '支持群晖、飞牛、极空间、Alist（WebDAV）及 SMB 共享目录。\n仅只读流式播放，凭据加密存于当前空间库。',
                  textAlign: TextAlign.center,
                  style: TextStyle(color: Color(0xffa1a9b3), height: 1.65),
                ),
                const SizedBox(height: 24),
                FilledButton.icon(
                  key: const Key('nas_add_server_btn'),
                  onPressed: _showAddNasDialog,
                  icon: const Icon(Icons.add_rounded),
                  label: const Text('添加 NAS 站点'),
                ),
              ],
            ),
          ),
        )
      else ...[
        SliverList.builder(
          itemCount: nas.servers.length,
          itemBuilder: (context, index) {
            final server = nas.servers[index];
            return ListTile(
              contentPadding: const EdgeInsets.symmetric(
                horizontal: 24,
                vertical: 6,
              ),
              leading: CircleAvatar(
                backgroundColor: const Color(0xff182b2b),
                child: Icon(Icons.storage_rounded, color: accent),
              ),
              title: Text(server.name),
              subtitle: Text(server.subtitle),
              trailing: IconButton(
                tooltip: '删除站点',
                icon: const Icon(Icons.delete_outline_rounded),
                onPressed: () =>
                    ref.read(nasProvider.notifier).deleteServer(server.id),
              ),
              onTap: () => context.push('/nas-browse', extra: server),
            );
          },
        ),
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(24, 20, 24, 16),
          sliver: SliverToBoxAdapter(
            child: Center(
              child: FilledButton.icon(
                key: const Key('nas_add_server_btn'),
                onPressed: _showAddNasDialog,
                icon: const Icon(Icons.add_rounded),
                label: const Text('添加 NAS 站点'),
              ),
            ),
          ),
        ),
      ],
    ];
  }

  Widget _vaultActions(bool busy) => ConstrainedBox(
    constraints: const BoxConstraints(maxWidth: 340),
    child: Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        FilledButton.icon(
          onPressed: busy ? null : () => context.push('/folders'),
          icon: const Icon(Icons.folder_open_rounded),
          label: const Text('按文件夹选择视频'),
        ),
        const SizedBox(height: 10),
        OutlinedButton.icon(
          key: const Key('open_local_scanner_btn'),
          onPressed: busy ? null : () => context.push('/scanner'),
          icon: const Icon(Icons.radar_rounded),
          label: const Text('扫描本地 / 浏览器 / M3U8 聚合导入'),
        ),
        const SizedBox(height: 6),
        Wrap(
          alignment: WrapAlignment.center,
          children: [
            TextButton(
              key: const Key('vault_import_copy'),
              onPressed: busy ? null : () => _importToVault(),
              child: const Text('系统选择器选视频'),
            ),
            TextButton(
              onPressed: busy ? null : () => _importToVault(all: true),
              child: const Text('系统选择器选文件'),
            ),
          ],
        ),
      ],
    ),
  );

  Widget _actions() => ConstrainedBox(
    constraints: const BoxConstraints(maxWidth: 340),
    child: Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        FilledButton.icon(
          onPressed: _picking ? null : () => _pick(),
          icon: const Icon(Icons.folder_open_rounded),
          label: Text(_picking ? '正在读取…' : '选择视频'),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: _picking ? null : () => context.push('/folders'),
          icon: const Icon(Icons.folder_copy_outlined),
          label: const Text('按文件夹选择视频'),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: _picking ? null : () => context.push('/scanner'),
          icon: const Icon(Icons.radar_rounded),
          label: const Text('内置全盘扫描（免系统选择器 / 支持 M3U8）'),
        ),
        const SizedBox(height: 6),
        TextButton(
          onPressed: _picking ? null : () => _pick(all: true),
          child: const Text('找不到视频？浏览所有文件'),
        ),
      ],
    ),
  );
}

class _FilmArt extends CustomPainter {
  const _FilmArt();

  @override
  void paint(Canvas canvas, Size size) {
    final scale = math.min(size.width / 300, size.height / 185);
    canvas.translate(size.width / 2, size.height / 2);
    canvas.scale(scale);
    final paint = Paint();
    final frame = RRect.fromRectAndRadius(
      const Rect.fromLTWH(-110, -68, 220, 136),
      const Radius.circular(18),
    );
    for (final angle in [-0.18, 0.13]) {
      canvas.save();
      canvas.rotate(angle);
      canvas.drawRRect(
        frame,
        paint
          ..color = angle < 0
              ? const Color(0xff26353d)
              : const Color(0xff33524f),
      );
      canvas.restore();
    }
    canvas.clipRRect(frame);
    paint.shader = const LinearGradient(
      begin: Alignment.topLeft,
      end: Alignment.bottomRight,
      colors: [Color(0xff98ebd0), Color(0xff397582)],
    ).createShader(frame.outerRect);
    canvas.drawRRect(frame, paint);
    paint.shader = null;
    canvas.drawCircle(
      const Offset(51, -26),
      19,
      paint..color = const Color(0xffccf9d9),
    );
    for (var i = 0; i < 3; i++) {
      final y = i * 25.0;
      final path = Path()
        ..moveTo(-110, -24 + y)
        ..cubicTo(-28, -52 + y, 4, 64 - y, 110, -30 + y)
        ..lineTo(110, 68)
        ..lineTo(-110, 68)
        ..close();
      canvas.drawPath(
        path,
        paint
          ..color = const [
            Color(0xff377873),
            Color(0xff235157),
            Color(0xff15343e),
          ][i],
      );
    }
    canvas.drawCircle(Offset.zero, 27, paint..color = const Color(0xff0d242b));
    canvas.drawPath(
      Path()
        ..moveTo(-7, -12)
        ..lineTo(13, 0)
        ..lineTo(-7, 12)
        ..close(),
      paint..color = const Color(0xffb6fae2),
    );
  }

  @override
  bool shouldRepaint(_FilmArt oldDelegate) => false;
}

class _NasServerDialog extends ConsumerStatefulWidget {
  const _NasServerDialog();

  @override
  ConsumerState<_NasServerDialog> createState() => _NasServerDialogState();
}

class _NasServerDialogState extends ConsumerState<_NasServerDialog> {
  String _protocol = 'webdav';
  final _nameCtrl = TextEditingController();
  final _urlCtrl = TextEditingController();
  final _shareCtrl = TextEditingController();
  final _userCtrl = TextEditingController();
  final _passCtrl = TextEditingController();
  bool _allowPlaintextNoAuth = false;
  bool _saving = false;
  String? _error;

  @override
  void dispose() {
    _nameCtrl.dispose();
    _urlCtrl.dispose();
    _shareCtrl.dispose();
    _userCtrl.dispose();
    _passCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    if (_urlCtrl.text.trim().isEmpty) {
      setState(() => _error = _protocol == 'smb' ? '请输入 SMB 主机 IP。' : '请输入 WebDAV HTTPS 地址。');
      return;
    }
    if (_protocol == 'smb' && _shareCtrl.text.trim().isEmpty) {
      setState(() => _error = '请输入 SMB 共享目录名。');
      return;
    }
    setState(() {
      _saving = true;
      _error = null;
    });
    try {
      await ref
          .read(nasProvider.notifier)
          .saveServer(
            server: NasServer(
              id: '',
              name: _nameCtrl.text.trim().isEmpty
                  ? _urlCtrl.text.trim()
                  : _nameCtrl.text.trim(),
              protocol: _protocol,
              baseUrl: _urlCtrl.text.trim(),
              shareName: _shareCtrl.text.trim(),
              username: _userCtrl.text.trim(),
              allowPlaintextNoAuth: _allowPlaintextNoAuth,
            ),
            password: _passCtrl.text,
          );
      if (mounted) Navigator.pop(context, true);
    } on NasException catch (e) {
      if (mounted) {
        setState(() {
          _saving = false;
          _error = e.detail ?? '保存失败，请检查地址与协议安全规则（明文 HTTP 禁止发送密码）。';
        });
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _saving = false;
          _error = '保存站点失败，请重试。';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('添加 NAS 站点'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Wrap(
              spacing: 8,
              children: [
                ChoiceChip(
                  label: const Text('WebDAV'),
                  selected: _protocol == 'webdav',
                  onSelected: (_) => setState(() => _protocol = 'webdav'),
                ),
                ChoiceChip(
                  label: const Text('SMB v2/v3'),
                  selected: _protocol == 'smb',
                  onSelected: (_) => setState(() => _protocol = 'smb'),
                ),
              ],
            ),
            const SizedBox(height: 12),
            TextField(
              key: const Key('nas_name_input'),
              controller: _nameCtrl,
              enabled: !_saving,
              decoration: const InputDecoration(
                labelText: '站点名称',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('nas_url_input'),
              controller: _urlCtrl,
              enabled: !_saving,
              decoration: InputDecoration(
                labelText: _protocol == 'smb'
                    ? '主机地址（如 192.168.1.10）'
                    : 'WebDAV 地址（推荐 https://...）',
                border: const OutlineInputBorder(),
              ),
            ),
            if (_protocol == 'smb') ...[
              const SizedBox(height: 10),
              TextField(
                key: const Key('nas_share_input'),
                controller: _shareCtrl,
                enabled: !_saving,
                decoration: const InputDecoration(
                  labelText: '共享目录名（Share）',
                  border: OutlineInputBorder(),
                ),
              ),
            ],
            const SizedBox(height: 10),
            TextField(
              key: const Key('nas_user_input'),
              controller: _userCtrl,
              enabled: !_saving,
              decoration: const InputDecoration(
                labelText: '用户名（匿名可留空）',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              key: const Key('nas_pass_input'),
              controller: _passCtrl,
              obscureText: true,
              enabled: !_saving,
              decoration: const InputDecoration(
                labelText: '密码（匿名可留空）',
                border: OutlineInputBorder(),
              ),
            ),
            if (_protocol == 'webdav') ...[
              const SizedBox(height: 6),
              CheckboxListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                controlAffinity: ListTileControlAffinity.leading,
                value: _allowPlaintextNoAuth,
                onChanged: _saving
                    ? null
                    : (v) => setState(() => _allowPlaintextNoAuth = v ?? false),
                title: const Text(
                  '允许无凭据明文 HTTP 兼容模式',
                  style: TextStyle(fontSize: 12),
                ),
              ),
            ],
            if (_error != null) ...[
              const SizedBox(height: 8),
              Text(
                _error!,
                style: const TextStyle(color: Color(0xffff8a80), fontSize: 12),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: _saving ? null : () => Navigator.pop(context, false),
          child: const Text('取消'),
        ),
        FilledButton(
          key: const Key('nas_save_submit'),
          onPressed: _saving ? null : _submit,
          child: Text(_saving ? '保存中…' : '保存'),
        ),
      ],
    );
  }
}
