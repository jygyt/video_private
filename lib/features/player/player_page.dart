import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../library/library.dart';
import 'engine.dart';

typedef EngineFactory = VideoEngine Function(
  Engine type,
  LocalVideo file,
  Duration position,
  bool play,
  double speed,
);

final engineFactory = Provider<EngineFactory>(
  (_) =>
      (type, file, position, play, speed) => switch (type) {
        Engine.media3 => Media3Engine(file, position, play, speed),
        Engine.mpv => MpvEngine(file, position, play, speed),
      },
);

class PlayerPage extends ConsumerStatefulWidget {
  const PlayerPage({super.key, required this.file});
  final LocalVideo file;

  @override
  ConsumerState<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends ConsumerState<PlayerPage>
    with WidgetsBindingObserver {
  late final Library _library;
  late final VaultService _vaultService;
  late VideoEngine _engine;
  bool _switching = false, _visible = true, _automatic = true, _active = true;
  bool _wasUnlockedOnDispose = true;
  Timer? _hide;
  double? _drag;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _library = ref.read(libraryProvider.notifier);
    _vaultService = ref.read(vaultServiceProvider);
    _start(
      EngineRouter.initial(widget.file),
      _library.resume(widget.file),
      true,
      1,
    );
  }

  void _start(Engine type, Duration position, bool play, double speed) {
    _engine = ref.read(engineFactory)(type, widget.file, position, play, speed);
    _engine.addListener(_changed);
    _armHide();
  }

  void _armHide() {
    _hide?.cancel();
    _hide = Timer(const Duration(seconds: 4), () {
      if (mounted &&
          _drag == null &&
          !_switching &&
          _engine.playing &&
          !_engine.loading &&
          _engine.failure == null) {
        setState(() => _visible = false);
      }
    });
  }

  void _changed() {
    if (!mounted || _switching) return;
    if (EngineRouter.canFallback(
      _engine.type,
      _engine.failure,
      automatic: _automatic,
    )) {
      unawaited(_switch(Engine.mpv, fallback: true));
      return;
    }
    setState(() {
      if (!_engine.playing || _engine.failure != null) _visible = true;
    });
  }

  Future<void> _switch(Engine type, {bool fallback = false}) async {
    if (_switching) return;
    final old = _engine;
    final play = old.playing || old.failure != null;
    old.removeListener(_changed);
    setState(() {
      _switching = _visible = true;
      _drag = null;
      _automatic = false;
    });
    await old.close();
    if (!mounted) return;
    setState(() {
      _start(type, old.position, _active && play, old.speed);
      _switching = false;
    });
    if (fallback) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('当前格式不受支持，已切换至 MPV。HDR 输出未确认。')),
      );
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _active = state == AppLifecycleState.resumed;
    if (!_active) _engine.send('pause');
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _hide?.cancel();
    final file = widget.file;
    final engine = _engine;
    engine.removeListener(_changed);
    unawaited(engine.close());
    final streamId = file.streamId;
    if (streamId != null) {
      unawaited(_vaultService.closePlaybackGrant(streamId));
    }
    // Publish progress outside the route's teardown frame only if session stays unlocked.
    final library = _library;
    if (_wasUnlockedOnDispose) {
      Future.microtask(
        () => library.remember(file, engine.position, engine.duration),
      );
    }
    super.dispose();
  }

  void _toggle() {
    _armHide();
    _engine.send(_engine.playing ? 'pause' : 'play');
  }

  void _seek(int ms) {
    _armHide();
    _engine.send('seek', ms.clamp(0, _engine.duration.inMilliseconds));
  }

  Future<void> _options() async {
    _hide?.cancel();
    final engine = _engine;
    final tracks = engine.tracks;
    final choice = await showModalBottomSheet<Object>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 24),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text(
                '播放设置',
                style: TextStyle(fontSize: 20, fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 16),
              const Text('播放内核'),
              Wrap(
                spacing: 8,
                children: [
                  for (final type in Engine.values)
                    ChoiceChip(
                      label: Text(type.label),
                      selected: engine.type == type,
                      onSelected: (_) => Navigator.pop(ctx, type),
                    ),
                ],
              ),
              const Text(
                'Media3 优先原生输出。切换 MPV 可能影响 HDR 效果。',
                style: TextStyle(fontSize: 12, color: Colors.white60),
              ),
              const SizedBox(height: 18),
              const Text('播放速度'),
              Wrap(
                spacing: 6,
                children: [
                  for (final rate in <double>[0.5, 1, 1.25, 1.5, 2])
                    ChoiceChip(
                      label: Text('$rate×'),
                      selected: rate == engine.speed,
                      onSelected: (_) => Navigator.pop(ctx, rate),
                    ),
                ],
              ),
              for (final subtitle in [false, true])
                if (tracks.any((t) => t.subtitle == subtitle)) ...[
                  const SizedBox(height: 18),
                  Text(subtitle ? '字幕' : '音轨'),
                  Wrap(
                    spacing: 8,
                    children: [
                      if (subtitle)
                        ChoiceChip(
                          label: const Text('关闭'),
                          selected: !tracks.any(
                            (t) => t.subtitle && t.selected,
                          ),
                          onSelected: (_) => Navigator.pop(ctx, 'off'),
                        ),
                      for (final track in tracks.where(
                        (t) => t.subtitle == subtitle,
                      ))
                        ChoiceChip(
                          label: Text(
                            track.label,
                            overflow: TextOverflow.ellipsis,
                          ),
                          selected: track.selected,
                          onSelected: (_) => Navigator.pop(ctx, track.id),
                        ),
                    ],
                  ),
                ],
            ],
          ),
        ),
      ),
    );
    if (!mounted || engine != _engine || _switching) return;
    if (choice is Engine && choice != engine.type) await _switch(choice);
    if (choice is double) await engine.send('speed', choice);
    if (choice is String) await engine.send('track', choice);
    if (mounted) _armHide();
  }

  @override
  Widget build(BuildContext context) {
    ref.listen<AuthState>(authProvider, (_, next) {
      if (!next.isUnlocked) {
        _wasUnlockedOnDispose = false;
        unawaited(_engine.send('pause'));
      }
    });
    final engine = _engine;
    final total = engine.duration.inMilliseconds;
    final progress = (_drag ?? engine.position.inMilliseconds.toDouble()).clamp(
      0.0,
      total.toDouble(),
    );
    final seekable = total > 0 && engine.seekable;
    return Scaffold(
      backgroundColor: Colors.black,
      body: Stack(
        fit: StackFit.expand,
        children: [
          if (!_switching)
            KeyedSubtree(key: ObjectKey(engine), child: engine.surface()),
          GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: () {
              setState(() => _visible = !_visible);
              _armHide();
            },
            onDoubleTap: _switching ? null : _toggle,
          ),
          if (_switching || engine.loading)
            const Center(child: CircularProgressIndicator()),
          if (!_switching && engine.failure != null)
            ColoredBox(
              color: Colors.black87,
              child: Center(
                child: SingleChildScrollView(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      const Text('无法播放这个文件', style: TextStyle(fontSize: 20)),
                      const SizedBox(height: 8),
                      const Text('请检查文件是否完整、读取权限是否有效。'),
                      const SizedBox(height: 12),
                      TextButton(
                        onPressed: () => _switch(engine.type),
                        child: const Text('重试'),
                      ),
                      TextButton(
                        onPressed: () => context.pop(),
                        child: const Text('返回列表'),
                      ),
                    ],
                  ),
                ),
              ),
            ),
          if (_visible && !_switching && engine.failure == null) ...[
            const IgnorePointer(
              child: DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [
                      Colors.black87,
                      Colors.transparent,
                      Colors.transparent,
                      Colors.black87,
                    ],
                    stops: [0, 0.35, 0.6, 1],
                  ),
                ),
              ),
            ),
            SafeArea(
              child: Stack(
                children: [
                  Align(
                    alignment: Alignment.topCenter,
                    child: Row(
                      children: [
                        BackButton(onPressed: () => context.pop()),
                        Expanded(
                          child: Text(
                            widget.file.name,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        Text(
                          engine.type.label,
                          style: const TextStyle(color: Colors.white70),
                        ),
                        IconButton(
                          onPressed: _options,
                          tooltip: '播放设置',
                          icon: const Icon(Icons.tune_rounded),
                        ),
                      ],
                    ),
                  ),
                  if (!engine.loading)
                    Center(
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          IconButton(
                            tooltip: '后退 10 秒',
                            iconSize: 32,
                            onPressed: seekable
                                ? () => _seek(progress.round() - 10000)
                                : null,
                            icon: const Icon(Icons.replay_10_rounded),
                          ),
                          const SizedBox(width: 18),
                          IconButton.filled(
                            tooltip: engine.playing ? '暂停' : '播放',
                            iconSize: 42,
                            onPressed: _toggle,
                            icon: Icon(
                              engine.playing
                                  ? Icons.pause_rounded
                                  : Icons.play_arrow_rounded,
                            ),
                          ),
                          const SizedBox(width: 18),
                          IconButton(
                            tooltip: '前进 10 秒',
                            iconSize: 32,
                            onPressed: seekable
                                ? () => _seek(progress.round() + 10000)
                                : null,
                            icon: const Icon(Icons.forward_10_rounded),
                          ),
                        ],
                      ),
                    ),
                  Align(
                    alignment: Alignment.bottomCenter,
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 16,
                        vertical: 8,
                      ),
                      child: Row(
                        children: [
                          Text(clock(Duration(milliseconds: progress.round()))),
                          Expanded(
                            child: SizedBox(
                              height: 48,
                              child: Slider(
                                min: 0,
                                max: total == 0 ? 1 : total.toDouble(),
                                value: progress,
                                onChanged: seekable
                                    ? (value) => setState(() => _drag = value)
                                    : null,
                                onChangeEnd: (value) {
                                  _seek(value.round());
                                  setState(() => _drag = null);
                                },
                              ),
                            ),
                          ),
                          Text(clock(engine.duration)),
                        ],
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }
}
