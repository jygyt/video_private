import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../library/library.dart';
import 'nas_controller.dart';
import 'nas_service.dart';

class NasBrowserPage extends ConsumerStatefulWidget {
  const NasBrowserPage({super.key, required this.server});
  final NasServer server;

  @override
  ConsumerState<NasBrowserPage> createState() => _NasBrowserPageState();
}

class _NasBrowserPageState extends ConsumerState<NasBrowserPage> {
  final List<String> _pathStack = [''];
  List<NasEntry> _entries = const [];
  bool _loading = true;
  bool _opening = false;
  String? _error;

  String get _currentPath => _pathStack.last;

  @override
  void initState() {
    super.initState();
    Future.microtask(_load);
  }

  Future<void> _load() async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return;
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final list = await ref
          .read(nasServiceProvider)
          .browse(
            sessionId: sid,
            serverId: widget.server.id,
            subPath: _currentPath,
          );
      if (!mounted) return;
      setState(() {
        _entries = list;
        _loading = false;
      });
    } on NasException catch (e) {
      if (!mounted) return;
      if (e.code == 'untrusted_cert' && e.detail != null) {
        setState(() => _loading = false);
        await _promptTrustCert(e.detail!);
        return;
      }
      setState(() {
        _loading = false;
        _error = e.code == 'locked' ? '会话已锁定，请重新登录。' : '连接 NAS 失败，请检查地址、凭据或网络。';
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          _loading = false;
          _error = '连接 NAS 失败，请检查网络或配置。';
        });
      }
    }
  }

  String _formatSha256(String raw) {
    final clean = raw.replaceAll(':', '').trim().toUpperCase();
    final parts = <String>[];
    for (var i = 0; i < clean.length; i += 2) {
      final end = i + 2 <= clean.length ? i + 2 : clean.length;
      parts.add(clean.substring(i, end));
    }
    return parts.join(':');
  }

  Future<void> _promptTrustCert(String sha256) async {
    final formatted = _formatSha256(sha256);
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('确认自签名证书指纹'),
        content: SelectableText(
          '服务器证书未通过系统受信任机构验证（或证书已变更）。\n\nSHA-256 指纹：\n$formatted\n\n请核对是否为你的局域网 NAS，确认后仅对该站点固定信任。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            key: const Key('trust_cert_confirm_btn'),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('信任并重试'),
          ),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    await ref
        .read(nasProvider.notifier)
        .saveServer(
          server: NasServer(
            id: widget.server.id,
            name: widget.server.name,
            protocol: widget.server.protocol,
            baseUrl: widget.server.baseUrl,
            shareName: widget.server.shareName,
            domain: widget.server.domain,
            username: widget.server.username,
            hasPassword: widget.server.hasPassword,
            allowPlaintextNoAuth: widget.server.allowPlaintextNoAuth,
            trustedCertSha256: sha256,
          ),
        );
    if (mounted) await _load();
  }

  Future<void> _play(NasEntry entry) async {
    if (_opening) return;
    setState(() => _opening = true);
    try {
      final video = await ref
          .read(nasProvider.notifier)
          .openNasStream(widget.server, entry);
      if (!mounted || video == null) return;
      final videos = _entries
          .where((e) => !e.isDirectory)
          .toList(growable: false);
      final idx = videos.indexWhere((e) => e.path == entry.path);
      if (videos.length > 1 && idx >= 0) {
        final byPath = {for (final row in videos) row.path: row};
        final nasNotifier = ref.read(nasProvider.notifier);
        final server = widget.server;
        context.push(
          '/play',
          extra: PlaybackRequest(
            initial: video,
            initialIndex: idx,
            queue: [
              for (final row in videos)
                PlaybackQueueEntry(id: row.path, name: row.name),
            ],
            resolveEntry: (q) async {
              final target = byPath[q.id];
              if (target == null) return null;
              return nasNotifier.openNasStream(server, target);
            },
          ),
        );
      } else {
        context.push('/play', extra: video);
      }
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('打开 NAS 视频流失败，请重试。')));
      }
    } finally {
      if (mounted) setState(() => _opening = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final accent = Theme.of(context).colorScheme.primary;
    return Scaffold(
      appBar: AppBar(
        title: Text(widget.server.name),
        leading: IconButton(
          icon: const Icon(Icons.arrow_back),
          onPressed: () {
            if (_pathStack.length > 1) {
              setState(() => _pathStack.removeLast());
              _load();
            } else {
              context.pop();
            }
          },
        ),
        actions: [
          IconButton(
            tooltip: '刷新目录',
            icon: const Icon(Icons.refresh_rounded),
            onPressed: _loading ? null : _load,
          ),
        ],
      ),
      body: SafeArea(
        child: Column(
          children: [
            if (_opening) const LinearProgressIndicator(minHeight: 3),
            Expanded(
              child: _loading
                  ? const Center(child: CircularProgressIndicator())
                  : _error != null
                  ? Center(
                      child: Padding(
                        padding: const EdgeInsets.all(24),
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(
                              _error!,
                              textAlign: TextAlign.center,
                              style: const TextStyle(color: Color(0xffff8a80)),
                            ),
                            const SizedBox(height: 12),
                            FilledButton(
                              onPressed: _load,
                              child: const Text('重试'),
                            ),
                          ],
                        ),
                      ),
                    )
                  : _entries.isEmpty
                  ? const Center(
                      child: Text(
                        '该目录下暂无视频文件。',
                        style: TextStyle(color: Color(0xffa1a9b3)),
                      ),
                    )
                  : ListView.builder(
                      itemCount: _entries.length,
                      itemBuilder: (context, index) {
                        final entry = _entries[index];
                        return ListTile(
                          leading: CircleAvatar(
                            backgroundColor: const Color(0xff182b2b),
                            child: Icon(
                              entry.isDirectory
                                  ? Icons.folder_rounded
                                  : Icons.play_arrow_rounded,
                              color: accent,
                            ),
                          ),
                          title: Text(
                            entry.name,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                          subtitle: entry.isDirectory
                              ? const Text('文件夹（只读浏览）')
                              : Text(entry.details),
                          onTap: () {
                            if (entry.isDirectory) {
                              setState(() => _pathStack.add(entry.path));
                              _load();
                            } else {
                              _play(entry);
                            }
                          },
                        );
                      },
                    ),
            ),
          ],
        ),
      ),
    );
  }
}
