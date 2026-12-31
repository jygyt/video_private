import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../nas/nas_controller.dart';
import '../nas/nas_service.dart';
import '../update/app_updater.dart';
import '../vault/vault_controller.dart';
import 'library.dart';

enum _HomeTab { local, vault, nas }

enum _VaultSort {
  newest('最新导入'),
  name('按名称'),
  size('按容量');

  const _VaultSort(this.label);
  final String label;
}

class LibraryPage extends ConsumerStatefulWidget {
  const LibraryPage({super.key});
  @override
  ConsumerState<LibraryPage> createState() => _LibraryPageState();
}

class _LibraryPageState extends ConsumerState<LibraryPage> {
  bool _picking = false;
  _HomeTab _tab = _HomeTab.local;
  final _vaultSearchCtrl = TextEditingController();
  String _vaultSearch = '';
  _VaultSort _vaultSort = _VaultSort.newest;
  String? _selectedFolder;
  bool _vaultSelecting = false;
  final Set<String> _selectedVaultIds = <String>{};

  @override
  void initState() {
    super.initState();
    Future.microtask(
      () => ref.read(appUpdateProvider.notifier).checkOnceSilently(),
    );
  }

  @override
  void dispose() {
    _vaultSearchCtrl.dispose();
    super.dispose();
  }

  List<VaultItem> _visibleVaultItems(List<VaultItem> items) {
    final query = _vaultSearch.trim().toLowerCase();
    final filtered = items
        .where((e) {
          if (_selectedFolder != null && e.folder != _selectedFolder) {
            return false;
          }
          if (query.isNotEmpty && !e.name.toLowerCase().contains(query)) {
            return false;
          }
          return true;
        })
        .toList(growable: true);
    switch (_vaultSort) {
      case _VaultSort.newest:
        filtered.sort((a, b) => b.createdAt.compareTo(a.createdAt));
      case _VaultSort.name:
        filtered.sort(
          (a, b) => a.name.toLowerCase().compareTo(b.name.toLowerCase()),
        );
      case _VaultSort.size:
        filtered.sort((a, b) => b.size.compareTo(a.size));
    }
    return filtered;
  }

  Future<void> _createVaultFolder() async {
    final name = await showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) => const _FolderNameDialog(title: '新建私密分组'),
    );
    if (name == null || !mounted) return;
    try {
      await ref.read(vaultProvider.notifier).createFolder(name);
      if (!mounted) return;
      setState(() => _selectedFolder = name.trim());
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('已创建分组「$name」。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('创建分组失败，请检查名称是否有效。')));
      }
    }
  }

  Future<void> _renameVaultFolder(String oldName) async {
    final next = await showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) =>
          _FolderNameDialog(title: '重命名分组', initialName: oldName),
    );
    if (next == null || next == oldName || !mounted) return;
    try {
      await ref.read(vaultProvider.notifier).renameFolder(oldName, next);
      if (!mounted) return;
      setState(() {
        if (_selectedFolder == oldName) _selectedFolder = next.trim();
      });
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('分组已重命名为「$next」。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('重命名分组失败。')));
      }
    }
  }

  Future<void> _deleteVaultFolder(String folderName) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('删除分组'),
        content: Text('确认删除分组「$folderName」吗？\n\n分组内的所有私密视频都会安全保留并自动归回「未分组」，不会删除任何视频文件。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            key: const Key('confirm_delete_folder_submit'),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('仅删除分组'),
          ),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    try {
      await ref.read(vaultProvider.notifier).deleteFolder(folderName);
      if (!mounted) return;
      setState(() {
        if (_selectedFolder == folderName) _selectedFolder = null;
      });
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('已删除分组「$folderName」，组内视频已保留在未分组。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('删除分组失败。')));
      }
    }
  }

  Future<void> _moveVaultItemsToFolder(List<VaultItem> targets) async {
    if (targets.isEmpty) return;
    final folders = ref.read(vaultProvider).folders;
    final chosen = await showDialog<String>(
      context: context,
      builder: (_) => _MoveToFolderDialog(
        folders: folders,
        currentFolder: targets.length == 1 ? targets.first.folder : null,
      ),
    );
    if (chosen == null || !mounted) return;
    try {
      final ids = targets.map((e) => e.id).toList(growable: false);
      final moved = await ref
          .read(vaultProvider.notifier)
          .moveItemsToFolder(ids, chosen);
      if (!mounted) return;
      setState(() {
        _selectedVaultIds.removeAll(ids);
        if (_selectedVaultIds.isEmpty) _vaultSelecting = false;
      });
      final label = chosen.isEmpty ? '未分组' : '「$chosen」';
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('已将 $moved 项移至 $label。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('移动分组失败，请重试。')));
      }
    }
  }

  String _formatStorageBytes(int bytes) {
    if (bytes >= 1 << 30) {
      return '${(bytes / (1 << 30)).toStringAsFixed(2)} GB';
    }
    if (bytes >= 1 << 20) {
      return '${(bytes / (1 << 20)).toStringAsFixed(1)} MB';
    }
    if (bytes >= 1 << 10) {
      return '${(bytes / (1 << 10)).toStringAsFixed(0)} KB';
    }
    return '$bytes B';
  }

  Future<void> _renameVaultItem(VaultItem item) async {
    final nextName = await showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _RenameVaultItemDialog(initialName: item.name),
    );
    if (nextName == null || !mounted) return;
    try {
      final updated = await ref
          .read(vaultProvider.notifier)
          .renameItem(item, nextName);
      if (!mounted || updated == null) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('已重命名为「${updated.name}」。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('重命名失败，请检查名称是否有效。')));
      }
    }
  }

  Future<void> _deleteVaultItems(List<VaultItem> targets) async {
    if (targets.isEmpty) return;
    final single = targets.length == 1;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(single ? '从私密库删除视频' : '批量删除私密视频'),
        content: Text(
          single
              ? '确认永久删除私密库中的「${targets.first.name}」吗？\n\n此操作将彻底移除库内加密 .vpriv 文件与索引，无法恢复（不会影响手机外部原片）。'
              : '确认从当前私密库永久删除已选的 ${targets.length} 个加密视频吗？\n\n此操作不可恢复（不会影响手机外部原片）。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            key: const Key('confirm_delete_vault_items_submit'),
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(single ? '确认删除' : '删除所选 (${targets.length})'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    try {
      final ids = targets.map((e) => e.id).toList(growable: false);
      final removed = await ref
          .read(vaultProvider.notifier)
          .deleteVaultItems(ids);
      if (!mounted) return;
      setState(() {
        _selectedVaultIds.removeAll(ids);
        if (_selectedVaultIds.isEmpty) _vaultSelecting = false;
      });
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text('已从私密库永久删除 $removed 项。')));
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('删除私密库条目失败，请重试。')));
      }
    }
  }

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

  Future<void> _playVaultItem(VaultItem item, List<VaultItem> visibleItems) async {
    try {
      final video = await ref
          .read(vaultProvider.notifier)
          .openPrivatePlayback(item);
      if (!mounted || video == null) return;
      final index = visibleItems.indexWhere((e) => e.id == item.id);
      if (visibleItems.length > 1 && index >= 0) {
        final byId = {for (final row in visibleItems) row.id: row};
        final vaultNotifier = ref.read(vaultProvider.notifier);
        context.push(
          '/play',
          extra: PlaybackRequest(
            initial: video,
            initialIndex: index,
            queue: [
              for (final row in visibleItems)
                PlaybackQueueEntry(id: row.id, name: row.name),
            ],
            resolveEntry: (entry) async {
              final target = byId[entry.id];
              if (target == null) return null;
              return vaultNotifier.openPrivatePlayback(target);
            },
          ),
        );
      } else {
        context.push('/play', extra: video);
      }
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
    final updateState = ref.watch(appUpdateProvider);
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
                            setState(() {
                              _tab = selected.first;
                              if (_tab != _HomeTab.vault) {
                                _vaultSelecting = false;
                                _selectedVaultIds.clear();
                              }
                            });
                            if (_tab == _HomeTab.vault) {
                              ref.read(vaultProvider.notifier).refresh();
                            } else if (_tab == _HomeTab.nas) {
                              ref.read(nasProvider.notifier).refresh();
                            }
                          },
                        ),
                        if (vault.pickerRecovery case final recovery?)
                          _pickerNotice(recovery, vault.busyMessage != null),
                        if (updateState.showBanner) ...[
                          const SizedBox(height: 12),
                          Container(
                            key: const Key('app_update_banner'),
                            padding: const EdgeInsets.all(12),
                            decoration: BoxDecoration(
                              color: const Color(0xff182b2b),
                              borderRadius: BorderRadius.circular(12),
                              border: Border.all(color: accent.withAlpha(90)),
                            ),
                            child: Row(
                              children: [
                                Icon(Icons.system_update_rounded, color: accent),
                                const SizedBox(width: 10),
                                Expanded(
                                  child: Text(
                                    '发现新版本 v${updateState.availableRelease!.version}',
                                    style: const TextStyle(fontSize: 13),
                                  ),
                                ),
                                if (!updateState.availableRelease!.forceUpdate)
                                  TextButton(
                                    onPressed: () => ref
                                        .read(appUpdateProvider.notifier)
                                        .dismissBanner(),
                                    child: const Text('忽略'),
                                  ),
                                FilledButton(
                                  key: const Key('app_update_banner_btn'),
                                  onPressed: () => showAppUpdateDialog(
                                    context,
                                    ref,
                                    updateState.availableRelease!,
                                  ),
                                  child: const Text('更新'),
                                ),
                              ],
                            ),
                          ),
                        ],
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
            onTap: () {
              if (files.length > 1) {
                context.push(
                  '/play',
                  extra: PlaybackRequest(
                    initial: file,
                    initialIndex: index,
                    queue: [
                      for (final row in files)
                        PlaybackQueueEntry(
                          id: row.uri,
                          name: row.name,
                          video: row,
                        ),
                    ],
                  ),
                );
              } else {
                context.push('/play', extra: file);
              }
            },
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
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(24, 8, 24, 8),
          sliver: SliverToBoxAdapter(
            child: Builder(
              builder: (context) {
                final visible = _visibleVaultItems(vault.items);
                final totalBytes = vault.items.fold<int>(
                  0,
                  (sum, item) => sum + item.size,
                );
                final validSelectedCount = vault.items
                    .where((e) => _selectedVaultIds.contains(e.id))
                    .length;
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            '共 ${vault.items.length} 项 · ${_formatStorageBytes(totalBytes)}',
                            key: const Key('vault_storage_summary'),
                            style: const TextStyle(
                              fontSize: 13,
                              color: Color(0xffa1a9b3),
                            ),
                          ),
                        ),
                        PopupMenuButton<_VaultSort>(
                          key: const Key('vault_sort_btn'),
                          tooltip: '排序方式',
                          initialValue: _vaultSort,
                          onSelected: (v) => setState(() => _vaultSort = v),
                          itemBuilder: (_) => [
                            for (final mode in _VaultSort.values)
                              PopupMenuItem<_VaultSort>(
                                value: mode,
                                child: Text(mode.label),
                              ),
                          ],
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 8,
                              vertical: 4,
                            ),
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                const Icon(Icons.sort_rounded, size: 18),
                                const SizedBox(width: 4),
                                Text(
                                  _vaultSort.label,
                                  style: const TextStyle(fontSize: 13),
                                ),
                              ],
                            ),
                          ),
                        ),
                        TextButton(
                          key: const Key('vault_batch_toggle_btn'),
                          onPressed: busy
                              ? null
                              : () => setState(() {
                                  _vaultSelecting = !_vaultSelecting;
                                  if (!_vaultSelecting) {
                                    _selectedVaultIds.clear();
                                  }
                                }),
                          child: Text(_vaultSelecting ? '完成' : '批量管理'),
                        ),
                      ],
                    ),
                    const SizedBox(height: 6),
                    SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      child: Row(
                        children: [
                          ChoiceChip(
                            key: const Key('vault_folder_all'),
                            label: Text('全部 (${vault.items.length})'),
                            selected: _selectedFolder == null,
                            onSelected: (_) =>
                                setState(() => _selectedFolder = null),
                          ),
                          if (vault.folders.isNotEmpty) ...[
                            const SizedBox(width: 8),
                            ChoiceChip(
                              key: const Key('vault_folder_ungrouped'),
                              label: Text(
                                '未分组 (${vault.items.where((e) => e.folder.isEmpty).length})',
                              ),
                              selected: _selectedFolder == '',
                              onSelected: (_) =>
                                  setState(() => _selectedFolder = ''),
                            ),
                          ],
                          for (final folder in vault.folders) ...[
                            const SizedBox(width: 8),
                            ChoiceChip(
                              key: Key('vault_folder_chip_$folder'),
                              label: Text(
                                '$folder (${vault.items.where((e) => e.folder == folder).length})',
                              ),
                              selected: _selectedFolder == folder,
                              onSelected: (_) =>
                                  setState(() => _selectedFolder = folder),
                            ),
                          ],
                          const SizedBox(width: 8),
                          ActionChip(
                            key: const Key('vault_new_folder_btn'),
                            avatar: const Icon(Icons.create_new_folder_outlined, size: 16),
                            label: const Text('新建分组'),
                            onPressed: busy ? null : _createVaultFolder,
                          ),
                        ],
                      ),
                    ),
                    if (_selectedFolder != null &&
                        _selectedFolder!.isNotEmpty &&
                        vault.folders.contains(_selectedFolder)) ...[
                      const SizedBox(height: 4),
                      Row(
                        children: [
                          Icon(Icons.folder_outlined, size: 16, color: accent),
                          const SizedBox(width: 6),
                          Expanded(
                            child: Text(
                              '当前分组：$_selectedFolder',
                              style: const TextStyle(
                                fontSize: 12,
                                color: Color(0xffa1a9b3),
                              ),
                            ),
                          ),
                          TextButton(
                            key: const Key('vault_rename_folder_btn'),
                            onPressed: busy
                                ? null
                                : () => _renameVaultFolder(_selectedFolder!),
                            child: const Text('重命名分组'),
                          ),
                          TextButton(
                            key: const Key('vault_delete_folder_btn'),
                            onPressed: busy
                                ? null
                                : () => _deleteVaultFolder(_selectedFolder!),
                            child: const Text(
                              '删除分组',
                              style: TextStyle(color: Color(0xffff8a80)),
                            ),
                          ),
                        ],
                      ),
                    ],
                    const SizedBox(height: 6),
                    TextField(
                      key: const Key('vault_search_field'),
                      controller: _vaultSearchCtrl,
                      onChanged: (v) => setState(() => _vaultSearch = v),
                      decoration: InputDecoration(
                        isDense: true,
                        hintText: '搜索私密视频名称…',
                        prefixIcon: const Icon(Icons.search_rounded, size: 20),
                        suffixIcon: _vaultSearch.isNotEmpty
                            ? IconButton(
                                tooltip: '清空搜索',
                                icon: const Icon(Icons.close_rounded, size: 18),
                                onPressed: () {
                                  _vaultSearchCtrl.clear();
                                  setState(() => _vaultSearch = '');
                                },
                              )
                            : null,
                        border: const OutlineInputBorder(),
                      ),
                    ),
                    if (_vaultSelecting) ...[
                      const SizedBox(height: 8),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: const Color(0xff182b2b),
                          borderRadius: BorderRadius.circular(10),
                        ),
                        child: Row(
                          children: [
                            Text(
                              '已选 $validSelectedCount 项',
                              style: const TextStyle(fontSize: 13),
                            ),
                            const Spacer(),
                            TextButton(
                              onPressed: () {
                                setState(() {
                                  final visibleIds = visible
                                      .map((e) => e.id)
                                      .toSet();
                                  if (visibleIds.every(
                                    _selectedVaultIds.contains,
                                  )) {
                                    _selectedVaultIds.removeAll(visibleIds);
                                  } else {
                                    _selectedVaultIds.addAll(visibleIds);
                                  }
                                });
                              },
                              child: const Text('全选'),
                            ),
                            TextButton.icon(
                              key: const Key('vault_batch_move_btn'),
                              onPressed: (busy || validSelectedCount == 0)
                                  ? null
                                  : () => _moveVaultItemsToFolder(
                                      vault.items
                                          .where(
                                            (e) => _selectedVaultIds.contains(
                                              e.id,
                                            ),
                                          )
                                          .toList(growable: false),
                                    ),
                              icon: const Icon(
                                Icons.drive_file_move_outlined,
                                size: 18,
                              ),
                              label: const Text('移至分组'),
                            ),
                            FilledButton.tonalIcon(
                              key: const Key('vault_batch_delete_btn'),
                              onPressed: (busy || validSelectedCount == 0)
                                  ? null
                                  : () => _deleteVaultItems(
                                      vault.items
                                          .where(
                                            (e) => _selectedVaultIds.contains(
                                              e.id,
                                            ),
                                          )
                                          .toList(growable: false),
                                    ),
                              icon: const Icon(
                                Icons.delete_forever_rounded,
                                size: 18,
                              ),
                              label: const Text('删除所选'),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ],
                );
              },
            ),
          ),
        ),
        ...() {
          final visible = _visibleVaultItems(vault.items);
          if (visible.isEmpty) {
            return <Widget>[
              const SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.symmetric(horizontal: 24, vertical: 32),
                  child: Center(
                    child: Text(
                      '没有匹配当前搜索条件的私密视频。',
                      style: TextStyle(color: Color(0xffa1a9b3)),
                    ),
                  ),
                ),
              ),
            ];
          }
          return <Widget>[
            SliverList.builder(
              itemCount: visible.length,
              itemBuilder: (context, index) {
                final item = visible[index];
                final thumbBytes = vault.thumbnails[item.id];
                final selected = _selectedVaultIds.contains(item.id);
                return ListTile(
                  contentPadding: const EdgeInsets.symmetric(
                    horizontal: 24,
                    vertical: 6,
                  ),
                  leading: _vaultSelecting
                      ? Checkbox(
                          key: Key('vault_select_${item.id}'),
                          value: selected,
                          onChanged: (v) => setState(() {
                            if (v == true) {
                              _selectedVaultIds.add(item.id);
                            } else {
                              _selectedVaultIds.remove(item.id);
                            }
                          }),
                        )
                      : ClipRRect(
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
                                      child: Icon(
                                        Icons.lock_rounded,
                                        color: accent,
                                      ),
                                    ),
                                  )
                                : ColoredBox(
                                    color: const Color(0xff182b2b),
                                    child: Icon(
                                      Icons.lock_rounded,
                                      color: accent,
                                    ),
                                  ),
                          ),
                        ),
                  title: Text(
                    item.name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  subtitle: Text(item.details),
                  trailing: _vaultSelecting
                      ? null
                      : Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            if (item.canDeleteOriginal)
                              IconButton(
                                tooltip: '安全删除原片',
                                icon: const Icon(Icons.delete_outline_rounded),
                                onPressed: busy
                                    ? null
                                    : () => _deleteOriginal(item),
                              ),
                            IconButton(
                              tooltip: '解密导出',
                              icon: const Icon(Icons.ios_share_rounded),
                              onPressed: busy
                                  ? null
                                  : () => _exportVaultItem(item),
                            ),
                            PopupMenuButton<String>(
                              key: Key('vault_item_more_${item.id}'),
                              tooltip: '更多操作',
                              enabled: !busy,
                              onSelected: (action) {
                                switch (action) {
                                  case 'move_folder':
                                    _moveVaultItemsToFolder([item]);
                                  case 'rename':
                                    _renameVaultItem(item);
                                  case 'delete_vault':
                                    _deleteVaultItems([item]);
                                }
                              },
                              itemBuilder: (_) => const [
                                PopupMenuItem<String>(
                                  value: 'move_folder',
                                  child: Text('移动到分组'),
                                ),
                                PopupMenuItem<String>(
                                  value: 'rename',
                                  child: Text('重命名'),
                                ),
                                PopupMenuItem<String>(
                                  value: 'delete_vault',
                                  child: Text(
                                    '从私密库删除',
                                    style: TextStyle(color: Color(0xffff8a80)),
                                  ),
                                ),
                              ],
                            ),
                          ],
                        ),
                  onTap: busy
                      ? null
                      : () {
                          if (_vaultSelecting) {
                            setState(() {
                              if (selected) {
                                _selectedVaultIds.remove(item.id);
                              } else {
                                _selectedVaultIds.add(item.id);
                              }
                            });
                          } else {
                            _playVaultItem(item, visible);
                          }
                        },
                );
              },
            ),
          ];
        }(),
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

class _RenameVaultItemDialog extends StatefulWidget {
  const _RenameVaultItemDialog({required this.initialName});
  final String initialName;

  @override
  State<_RenameVaultItemDialog> createState() => _RenameVaultItemDialogState();
}

class _RenameVaultItemDialogState extends State<_RenameVaultItemDialog> {
  late final TextEditingController _ctrl;
  String? _error;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.initialName);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  void _submit() {
    final text = _ctrl.text.trim();
    if (text.isEmpty) {
      setState(() => _error = '名称不能为空。');
      return;
    }
    Navigator.pop(context, text);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('重命名私密视频'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          TextField(
            key: const Key('rename_vault_item_input'),
            controller: _ctrl,
            autofocus: true,
            decoration: const InputDecoration(
              labelText: '新显示名称',
              border: OutlineInputBorder(),
            ),
            onSubmitted: (_) => _submit(),
          ),
          if (_error != null) ...[
            const SizedBox(height: 8),
            Text(
              _error!,
              style: const TextStyle(color: Color(0xffff8a80), fontSize: 12),
            ),
          ],
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(
          key: const Key('rename_vault_item_submit'),
          onPressed: _submit,
          child: const Text('保存'),
        ),
      ],
    );
  }
}

class _FolderNameDialog extends StatefulWidget {
  const _FolderNameDialog({required this.title, this.initialName = ''});
  final String title;
  final String initialName;

  @override
  State<_FolderNameDialog> createState() => _FolderNameDialogState();
}

class _FolderNameDialogState extends State<_FolderNameDialog> {
  late final TextEditingController _ctrl;
  String? _error;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.initialName);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  void _submit() {
    final clean = _ctrl.text.trim();
    if (clean.isEmpty) {
      setState(() => _error = '分组名称不能为空。');
      return;
    }
    Navigator.pop(context, clean);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.title),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          TextField(
            key: const Key('folder_name_input'),
            controller: _ctrl,
            autofocus: true,
            decoration: const InputDecoration(
              labelText: '分组名称（如：电影 / 收藏）',
              border: OutlineInputBorder(),
            ),
            onSubmitted: (_) => _submit(),
          ),
          if (_error != null) ...[
            const SizedBox(height: 8),
            Text(
              _error!,
              style: const TextStyle(color: Color(0xffff8a80), fontSize: 12),
            ),
          ],
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(
          key: const Key('folder_name_submit'),
          onPressed: _submit,
          child: const Text('确定'),
        ),
      ],
    );
  }
}

class _MoveToFolderDialog extends StatefulWidget {
  const _MoveToFolderDialog({
    required this.folders,
    this.currentFolder,
  });

  final List<String> folders;
  final String? currentFolder;

  @override
  State<_MoveToFolderDialog> createState() => _MoveToFolderDialogState();
}

class _MoveToFolderDialogState extends State<_MoveToFolderDialog> {
  final _newFolderCtrl = TextEditingController();

  @override
  void dispose() {
    _newFolderCtrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('移动到分组'),
      content: SizedBox(
        width: 320,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              ListTile(
                key: const Key('move_target_ungrouped'),
                contentPadding: EdgeInsets.zero,
                leading: const Icon(Icons.folder_off_outlined),
                title: const Text('未分组'),
                trailing: widget.currentFolder == ''
                    ? const Icon(Icons.check_rounded)
                    : null,
                onTap: () => Navigator.pop(context, ''),
              ),
              for (final f in widget.folders)
                ListTile(
                  key: Key('move_target_$f'),
                  contentPadding: EdgeInsets.zero,
                  leading: const Icon(Icons.folder_outlined),
                  title: Text(f),
                  trailing: widget.currentFolder == f
                      ? const Icon(Icons.check_rounded)
                      : null,
                  onTap: () => Navigator.pop(context, f),
                ),
              const Divider(),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      key: const Key('move_new_folder_input'),
                      controller: _newFolderCtrl,
                      decoration: const InputDecoration(
                        isDense: true,
                        hintText: '或输入新分组名并移入…',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  FilledButton(
                    key: const Key('move_new_folder_submit'),
                    onPressed: () {
                      final name = _newFolderCtrl.text.trim();
                      if (name.isNotEmpty) Navigator.pop(context, name);
                    },
                    child: const Text('新建'),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('取消'),
        ),
      ],
    );
  }
}
