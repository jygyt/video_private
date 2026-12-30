import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import 'library.dart';

class LibraryPage extends ConsumerStatefulWidget {
  const LibraryPage({super.key});
  @override
  ConsumerState<LibraryPage> createState() => _LibraryPageState();
}

class _LibraryPageState extends ConsumerState<LibraryPage> {
  bool _picking = false;

  Future<void> _pick({bool all = false}) async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final files = await ref.read(storageProvider).pick(all: all);
      if (!mounted || files.isEmpty) return;
      ref.read(libraryProvider.notifier).add(files);
      if (files.length == 1) context.push('/play', extra: files.single);
    } on PlatformException {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(const SnackBar(content: Text('无法读取所选文件，请重新选择本机视频。')));
      }
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final files = ref.watch(libraryProvider);
    final library = ref.read(libraryProvider.notifier);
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
                    child: Row(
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
                              title: const Text('单空间隐私与本地播放'),
                              content: const Text(
                                '当前版本已完成本地离线登录、SQLCipher 加密空间基座、自动锁定与窗口/视频层防截屏保护。\n\n普通播放仅读取所选文件，不会更改或删除原片；.vpriv 加密入库与原片安全删除将在下一阶段交付。',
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
                  ),
                ),
                if (files.isEmpty)
                  SliverFillRemaining(
                    hasScrollBody: false,
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 24,
                        vertical: 28,
                      ),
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
                            style: TextStyle(
                              fontSize: 28,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          const SizedBox(height: 12),
                          const Text(
                            '选择一个视频直接播放，或多选建立播放列表。\n仅读取所选文件，不会更改原片。',
                            textAlign: TextAlign.center,
                            style: TextStyle(
                              color: Color(0xffa1a9b3),
                              height: 1.75,
                            ),
                          ),
                          const SizedBox(height: 36),
                          _actions(),
                        ],
                      ),
                    ),
                  )
                else ...[
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(24, 28, 12, 10),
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
                            if (position > Duration.zero)
                              '继续播放 ${clock(position)}',
                          ].join('   ·   '),
                        ),
                        onTap: () => context.push('/play', extra: file),
                      );
                    },
                  ),
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(24, 28, 24, 12),
                    sliver: SliverToBoxAdapter(
                      child: Center(child: _actions()),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }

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
