import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../library/library.dart' show LocalVideo, clock;
import '../vault/vault_controller.dart';
import 'local_scanner_service.dart';

enum _ScanFilter { all, browser, m3u8 }

class ScannerPage extends ConsumerStatefulWidget {
  const ScannerPage({super.key, this.browseFolders = false});

  final bool browseFolders;

  @override
  ConsumerState<ScannerPage> createState() => _ScannerPageState();
}

class _ScannerPageState extends ConsumerState<ScannerPage> {
  static int _nextRequestId = 0;
  late final LocalScannerService _scanner;
  int? _requestId;
  String _folder = '';
  List<String> _folders = const [];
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
    _scanner = ref.read(localScannerServiceProvider);
    Future.microtask(_loadPermissionAndScan);
  }

  @override
  void dispose() {
    _cancelScan();
    super.dispose();
  }

  void _cancelScan() {
    final id = _requestId;
    if (id != null) unawaited(_scanner.cancelScan(id));
    _requestId = null;
  }

  Future<void> _loadPermissionAndScan() async {
    if (!mounted) return;
    setState(() => _checking = true);
    try {
      final granted = await _scanner.hasAllFilesAccess();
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
          .runWithSystemPicker(_scanner.requestAllFilesAccess);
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

  Future<void> _scan({String? folder}) async {
    if (!mounted || _scanning) return;
    final id = ++_nextRequestId;
    _requestId = id;
    final target = folder ?? _folder;
    setState(() => _scanning = true);
    try {
      final listing = await _scanner.scanLocalVideos(
        requestId: id,
        folder: widget.browseFolders ? target : null,
      );
      if (!mounted || _requestId != id) return;
      setState(() {
        _folder = target;
        _folders = listing.folders;
        _allItems = listing.items;
        if (_selectedPaths.isNotEmpty) {
          _selectedPaths.retainAll(_allItems.map((e) => e.path).toSet());
        }
      });
    } catch (_) {
      if (mounted && _requestId == id) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(
            SnackBar(
              content: Text(
                widget.browseFolders ? '无法打开文件夹，请检查存储权限。' : '扫描本地视频失败，请检查存储权限。',
              ),
            ),
          );
      }
    } finally {
      if (mounted && _requestId == id) {
        _requestId = null;
        setState(() => _scanning = false);
      }
    }
  }

  void _goUp() {
    if (_importing) return;
    if (_scanning) {
      _cancelScan();
      setState(() => _scanning = false);
      return;
    }
    final slash = _folder.lastIndexOf('/');
    _scan(folder: slash < 0 ? '' : _folder.substring(0, slash));
  }

  List<ScannedMediaItem> get _filteredItems => switch (_filter) {
    _ScanFilter.all => _allItems,
    _ScanFilter.browser =>
      _allItems.where((e) => e.isBrowserDownload).toList(growable: false),
    _ScanFilter.m3u8 =>
      _allItems.where((e) => e.isM3u8).toList(growable: false),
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
      if (!mounted || ref.read(authProvider).sessionId != sid) return;
      setState(() {
        _importing = false;
        _selectedPaths.clear();
      });
      await ref.read(vaultProvider.notifier).refresh();
      if (!mounted || ref.read(authProvider).sessionId != sid) return;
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
              '${summary.failed > 0 ? ' · 失败 ${summary.failed} 项' : ''}'
              '${summary.vendorShadow > 0 ? '\n注意：检测到系统生成了防误删影子文件（如 .hwbk），请前往系统「最近删除」彻底清空。' : ''}',
            ),
          ),
        );
    } catch (_) {
      if (mounted && ref.read(authProvider).sessionId == sid) {
        setState(() => _importing = false);
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(
            const SnackBar(content: Text('批量加密导入中断或失败，未校验项原片已保留。')),
          );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: _folder.isEmpty || _importing,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && _folder.isNotEmpty) _goUp();
      },
      child: _buildPage(context),
    );
  }

  Widget _buildPage(BuildContext context) {
    final visible = _filteredItems;
    final accent = Theme.of(context).colorScheme.primary;
    final selectedCount = _selectedPaths.length;

    return Scaffold(
      appBar: AppBar(
        title: Text(widget.browseFolders ? '按文件夹选择视频' : '本地扫描与 M3U8 聚合导入'),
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
                        if (widget.browseFolders)
                          Expanded(
                            child: Text(
                              _folder.isEmpty ? '内部存储' : '内部存储 / $_folder',
                              maxLines: 2,
                              overflow: TextOverflow.ellipsis,
                            ),
                          )
                        else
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
                                  onSelected: (_) => setState(
                                    () => _filter = _ScanFilter.m3u8,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        if (!_scanning && visible.isNotEmpty)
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
                            child: Text(
                              visible.every(
                                    (e) => _selectedPaths.contains(e.path),
                                  )
                                  ? '取消全选'
                                  : '全选',
                            ),
                          ),
                      ],
                    ),
                  ),
                  if (_importing) const LinearProgressIndicator(minHeight: 3),
                  Expanded(
                    child: _scanning
                        ? Center(
                            child: Column(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                const CircularProgressIndicator(),
                                if (!widget.browseFolders) ...[
                                  const SizedBox(height: 16),
                                  TextButton(
                                    onPressed: () {
                                      _cancelScan();
                                      context.pushReplacement('/folders');
                                    },
                                    child: const Text('停止扫描，按文件夹选择'),
                                  ),
                                ],
                              ],
                            ),
                          )
                        : visible.isEmpty && _folders.isEmpty
                        ? Center(
                            child: Text(
                              widget.browseFolders
                                  ? '此文件夹中没有可用视频。'
                                  : '当前筛选下未扫描到视频文件。',
                              style: const TextStyle(color: Color(0xffa1a9b3)),
                            ),
                          )
                        : ListView.builder(
                            itemCount: _folders.length + visible.length,
                            itemBuilder: (context, index) {
                              if (index < _folders.length) {
                                final name = _folders[index];
                                return ListTile(
                                  leading: Icon(
                                    Icons.folder_rounded,
                                    color: accent,
                                  ),
                                  title: Text(
                                    name,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                  trailing: const Icon(
                                    Icons.chevron_right_rounded,
                                  ),
                                  onTap: _importing
                                      ? null
                                      : () => _scan(
                                          folder: _folder.isEmpty
                                              ? name
                                              : '$_folder/$name',
                                        ),
                                );
                              }
                              final item = visible[index - _folders.length];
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
                                            Uri.file(
                                              item.path,
                                              windows: false,
                                            ).toString(),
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
                          if (widget.browseFolders)
                            const Padding(
                              padding: EdgeInsets.symmetric(vertical: 6),
                              child: Text(
                                '仅复制当前文件夹中勾选的视频，保留原片。',
                                style: TextStyle(fontSize: 13),
                              ),
                            )
                          else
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
                            onPressed:
                                (_scanning || _importing || selectedCount == 0)
                                ? null
                                : _startBatchImport,
                            icon: const Icon(
                              Icons.enhanced_encryption_outlined,
                            ),
                            label: Text(
                              _importing
                                  ? '正在加密合并与校验…'
                                  : '加密导入私密库（已选 $selectedCount 项）',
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
            Text(
              widget.browseFolders
                  ? '开启后可以在应用内逐层浏览文件夹，直接播放或加密复制视频。也可以返回使用系统选择器，仅授权单个文件。'
                  : '开启后可直接扫描手机下载目录与浏览器缓存，自动聚合本地 M3U8 和分片。删除原片前会单独确认。',
              textAlign: TextAlign.center,
              style: const TextStyle(color: Color(0xffa1a9b3), height: 1.6),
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
              child: const Text('我已开启，重新检查'),
            ),
          ],
        ),
      ),
    ),
  );
}
