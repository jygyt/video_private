import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../library/library.dart' show LocalVideo, clock;
import '../vault/vault_controller.dart';
import 'local_scanner_service.dart';

enum _ScanFilter { all, browser, m3u8 }

class ScannerPage extends ConsumerStatefulWidget {
  const ScannerPage({super.key});

  @override
  ConsumerState<ScannerPage> createState() => _ScannerPageState();
}

class _ScannerPageState extends ConsumerState<ScannerPage> {
  bool _checking = true;
  bool _hasAccess = false;
  bool _scanning = false;
  bool _importing = false;
  bool _deleteAfterVerify = false;
  _ScanFilter _filter = _ScanFilter.all;
  List<ScannedMediaItem> _allItems = const [];
  final Set<String> _selectedPaths = {};

  @override
  void initState() {
    super.initState();
    Future.microtask(_loadPermissionAndScan);
  }

  Future<void> _loadPermissionAndScan() async {
    setState(() => _checking = true);
    try {
      final granted = await ref
          .read(localScannerServiceProvider)
          .hasAllFilesAccess();
      if (!mounted) return;
      setState(() {
        _hasAccess = granted;
        _checking = false;
      });
      if (granted) await _scan();
    } catch (_) {
      if (mounted) setState(() => _checking = false);
    }
  }

  Future<void> _requestPermission() async {
    try {
      await ref
          .read(authProvider.notifier)
          .runWithSystemPicker(
            () => ref.read(localScannerServiceProvider).requestAllFilesAccess(),
          );
      if (!mounted) return;
      await _loadPermissionAndScan();
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('无法打开系统存储权限设置页。')));
      }
    }
  }

  Future<void> _scan() async {
    if (_scanning) return;
    setState(() => _scanning = true);
    try {
      final list = await ref
          .read(localScannerServiceProvider)
          .scanLocalVideos();
      if (!mounted) return;
      setState(() {
        _allItems = list;
        _selectedPaths.removeWhere((p) => !list.any((e) => e.path == p));
        _scanning = false;
      });
    } catch (_) {
      if (mounted) {
        setState(() => _scanning = false);
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('扫描本地视频失败，请检查存储权限。')));
      }
    }
  }

  List<ScannedMediaItem> get _filteredItems => switch (_filter) {
    _ScanFilter.all => _allItems,
    _ScanFilter.browser =>
      _allItems.where((e) => e.isBrowserDownload).toList(growable: false),
    _ScanFilter.m3u8 => _allItems.where((e) => e.isM3u8).toList(growable: false),
  };

  Future<void> _startBatchImport() async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || _importing) return;
    final selected = _allItems
        .where((e) => _selectedPaths.contains(e.path))
        .toList(growable: false);
    if (selected.isEmpty) return;

    if (_deleteAfterVerify) {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('确认入库后永久删除原片'),
          content: Text(
            '已选择 ${selected.length} 项视频（含 M3U8 将按分片流式合并为一个加密 .vpriv 文件）。\n\n'
            '每个条目仅在加密全量回读与源 SHA-256 校验均通过后才会永久删除手机原文件及 M3U8 分片（不进回收站，不可撤销）。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              key: const Key('scanner_confirm_delete_import'),
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认加密并删原片'),
            ),
          ],
        ),
      );
      if (confirmed != true || !mounted) return;
    }

    setState(() => _importing = true);
    try {
      final summary = await ref
          .read(localScannerServiceProvider)
          .importScannedItems(
            sessionId: sid,
            items: selected,
            deleteAfterVerify: _deleteAfterVerify,
          );
      if (!mounted) return;
      setState(() {
        _importing = false;
        _selectedPaths.clear();
      });
      await ref.read(vaultProvider.notifier).refresh();
      if (_deleteAfterVerify && summary.deleted > 0) {
        await _scan();
      }
      if (!mounted) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(
          SnackBar(
            content: Text(
              '已入库 ${summary.imported} 项'
              '${summary.skipped > 0 ? ' · 跳过重复 ${summary.skipped} 项' : ''}'
              ' · 已删原片 ${summary.deleted} 项 · 保留 ${summary.kept} 项'
              '${summary.failed > 0 ? ' · 失败 ${summary.failed} 项' : ''}',
            ),
          ),
        );
    } catch (_) {
      if (mounted) {
        setState(() => _importing = false);
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('批量加密导入中断或失败，未校验项原片已保留。')));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final visible = _filteredItems;
    final accent = Theme.of(context).colorScheme.primary;
    final selectedCount = _selectedPaths.length;

    return Scaffold(
      appBar: AppBar(
        title: const Text('本地扫描与 M3U8 聚合导入'),
        actions: [
          if (_hasAccess && !_importing)
            IconButton(
              tooltip: '重新扫描',
              icon: const Icon(Icons.refresh_rounded),
              onPressed: _scanning ? null : _scan,
            ),
        ],
      ),
      body: SafeArea(
        child: _checking
            ? const Center(child: CircularProgressIndicator())
            : !_hasAccess
            ? _permissionView(accent)
            : Column(
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
                    child: Row(
                      children: [
                        Expanded(
                          child: Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: [
                              ChoiceChip(
                                label: Text('全部 (${_allItems.length})'),
                                selected: _filter == _ScanFilter.all,
                                onSelected: (_) =>
                                    setState(() => _filter = _ScanFilter.all),
                              ),
                              ChoiceChip(
                                label: const Text('浏览器下载'),
                                selected: _filter == _ScanFilter.browser,
                                onSelected: (_) => setState(
                                  () => _filter = _ScanFilter.browser,
                                ),
                              ),
                              ChoiceChip(
                                label: const Text('M3U8 缓存'),
                                selected: _filter == _ScanFilter.m3u8,
                                onSelected: (_) =>
                                    setState(() => _filter = _ScanFilter.m3u8),
                              ),
                            ],
                          ),
                        ),
                        if (visible.isNotEmpty)
                          TextButton(
                            onPressed: _importing
                                ? null
                                : () {
                                    setState(() {
                                      final allSelected = visible.every(
                                        (e) => _selectedPaths.contains(e.path),
                                      );
                                      if (allSelected) {
                                        for (final item in visible) {
                                          _selectedPaths.remove(item.path);
                                        }
                                      } else {
                                        for (final item in visible) {
                                          _selectedPaths.add(item.path);
                                        }
                                      }
                                    });
                                  },
                            child: const Text('全选'),
                          ),
                      ],
                    ),
                  ),
                  if (_importing)
                    const LinearProgressIndicator(minHeight: 3),
                  Expanded(
                    child: _scanning
                        ? const Center(child: CircularProgressIndicator())
                        : visible.isEmpty
                        ? const Center(
                            child: Text(
                              '当前筛选下未扫描到视频文件。',
                              style: TextStyle(color: Color(0xffa1a9b3)),
                            ),
                          )
                        : ListView.builder(
                            itemCount: visible.length,
                            itemBuilder: (context, index) {
                              final item = visible[index];
                              final checked = _selectedPaths.contains(
                                item.path,
                              );
                              return ListTile(
                                leading: Checkbox(
                                  value: checked,
                                  onChanged: _importing
                                      ? null
                                      : (v) {
                                          setState(() {
                                            if (v == true) {
                                              _selectedPaths.add(item.path);
                                            } else {
                                              _selectedPaths.remove(item.path);
                                            }
                                          });
                                        },
                                ),
                                title: Text(
                                  item.name,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                ),
                                subtitle: Text(
                                  [
                                    if (item.isM3u8)
                                      'M3U8 聚合 · ${item.segmentCount} 分片'
                                    else
                                      item.ext.toUpperCase(),
                                    item.sizeLabel,
                                    if (item.durationMs > 0)
                                      clock(
                                        Duration(milliseconds: item.durationMs),
                                      ),
                                    if (item.isBrowserDownload) '浏览器下载',
                                    if (item.folder.isNotEmpty) item.folder,
                                  ].join(' · '),
                                  maxLines: 2,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(fontSize: 12),
                                ),
                                trailing: IconButton(
                                  tooltip: '直接播放',
                                  icon: Icon(
                                    Icons.play_circle_outline_rounded,
                                    color: accent,
                                  ),
                                  onPressed: _importing
                                      ? null
                                      : () => context.push(
                                          '/play',
                                          extra: LocalVideo(
                                            'file://${item.path}',
                                            item.isM3u8
                                                ? '${item.name}.m3u8'
                                                : item.name,
                                            item.size,
                                          ),
                                        ),
                                ),
                                onTap: _importing
                                    ? null
                                    : () {
                                        setState(() {
                                          if (checked) {
                                            _selectedPaths.remove(item.path);
                                          } else {
                                            _selectedPaths.add(item.path);
                                          }
                                        });
                                      },
                              );
                            },
                          ),
                  ),
                  Material(
                    color: const Color(0xff171b21),
                    child: Container(
                      padding: const EdgeInsets.fromLTRB(16, 8, 16, 16),
                      decoration: const BoxDecoration(
                        border: Border(top: BorderSide(color: Colors.white12)),
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          CheckboxListTile(
                            key: const Key('scanner_delete_toggle'),
                            dense: true,
                            contentPadding: EdgeInsets.zero,
                            controlAffinity: ListTileControlAffinity.leading,
                            value: _deleteAfterVerify,
                            onChanged: _importing
                                ? null
                                : (v) => setState(
                                    () => _deleteAfterVerify = v ?? false,
                                  ),
                            title: const Text(
                              '校验入库后自动永久删除原片（含 M3U8 分片）',
                              style: TextStyle(fontSize: 13),
                            ),
                          ),
                          const SizedBox(height: 6),
                          FilledButton.icon(
                            key: const Key('scanner_import_submit'),
                            onPressed: (_importing || selectedCount == 0)
                                ? null
                                : _startBatchImport,
                            icon: const Icon(
                              Icons.enhanced_encryption_outlined,
                            ),
                            label: Text(
                              _importing
                                  ? '正在加密合并与校验…'
                                  : '加密拉入私密库（已选 $selectedCount 项）',
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ],
              ),
      ),
    );
  }

  Widget _permissionView(Color accent) => Center(
    child: Padding(
      padding: const EdgeInsets.all(24),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 420),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Icon(Icons.folder_special_outlined, size: 56, color: accent),
            const SizedBox(height: 16),
            const Text(
              '需要全文件扫描权限',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 22, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 10),
            const Text(
              '开启后可直接扫描手机下载目录与浏览器缓存（自动把每个 M3U8 和几百个 .ts 碎片聚合成 1 条视频），免去在系统文件选择器里逐个翻找的麻烦，且仍只在你确认后才删除原片。',
              textAlign: TextAlign.center,
              style: TextStyle(color: Color(0xffa1a9b3), height: 1.6),
            ),
            const SizedBox(height: 24),
            FilledButton.icon(
              onPressed: _requestPermission,
              icon: const Icon(Icons.security_rounded),
              label: const Text('前往开启全文件访问权限'),
            ),
            const SizedBox(height: 10),
            TextButton(
              onPressed: _loadPermissionAndScan,
              child: const Text('我已开启，立即扫描'),
            ),
          ],
        ),
      ),
    ),
  );
}
