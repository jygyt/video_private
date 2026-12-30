import 'dart:async';

import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../library/library.dart';
import 'engine.dart';

typedef EngineFactory =
    VideoEngine Function(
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

enum _ResizeMode {
  fit('适应', 'fit'),
  fill('铺满', 'fill'),
  stretch('拉伸', 'stretch');

  const _ResizeMode(this.label, this.wire);
  final String label;
  final String wire;
}

class PlayerPage extends ConsumerStatefulWidget {
  const PlayerPage({super.key, required this.file});
  final LocalVideo file;

  @override
  ConsumerState<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends ConsumerState<PlayerPage>
    with WidgetsBindingObserver {
  static const _deviceChannel = MethodChannel('vp/device');

  late final Library _library;
  late final VaultService _vaultService;
  late VideoEngine _engine;
  bool _switching = false;
  bool _visible = true;
  bool _automatic = true;
  bool _active = true;
  bool _wasUnlockedOnDispose = true;
  bool _screenLocked = false;
  bool _landscape = false;
  bool _backgroundAudio = false;
  bool _inPip = false;
  _ResizeMode _resizeMode = _ResizeMode.fit;
  double? _preBoostSpeed;
  Timer? _hide;
  double? _drag;
  double? _dragOrigin;
  String? _hudText;
  Timer? _hudTimer;
  double _brightness = 0.5;
  double _volume = 0.5;
  bool _verticalIsLeft = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _library = ref.read(libraryProvider.notifier);
    _vaultService = ref.read(vaultServiceProvider);
    unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky));
    _start(
      EngineRouter.initial(widget.file),
      _library.resume(widget.file),
      true,
      1,
    );
  }

  void _start(Engine type, Duration position, bool play, double speed) {
    if (kDebugMode) {
      unawaited(
        _vaultService
            .debugBreadcrumb(
              'PLAYER_PAGE_INIT engine=${type.name} private=${widget.file.isPrivate} ext=${widget.file.extension}',
            )
            .catchError((_) {}),
      );
    }
    _engine = ref.read(engineFactory)(type, widget.file, position, play, speed);
    _engine.addListener(_changed);
    if (_resizeMode != _ResizeMode.fit) {
      unawaited(_engine.send('resize', _resizeMode.wire));
    }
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

  void _showHud(String text, {bool autoClear = true}) {
    _hudTimer?.cancel();
    setState(() => _hudText = text);
    if (autoClear) {
      _hudTimer = Timer(const Duration(milliseconds: 900), () {
        if (mounted) setState(() => _hudText = null);
      });
    }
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
    if (_active) _inPip = false;
    final allowBackground =
        !widget.file.isPrivate && (_backgroundAudio || _inPip);
    if (!_active && !allowBackground) {
      _engine.send('pause');
    }
  }

  Future<void> _enterPip() async {
    if (widget.file.isPrivate) return;
    _inPip = true;
    try {
      final ok = await _deviceChannel.invokeMethod<bool>(
        'enterPictureInPicture',
        {'allowPip': true},
      );
      if (ok != true && mounted) {
        _inPip = false;
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(const SnackBar(content: Text('当前设备不支持画中画模式。')));
      }
    } catch (_) {
      _inPip = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _hide?.cancel();
    _hudTimer?.cancel();
    unawaited(
      _deviceChannel.invokeMethod<void>('setBrightness', -1.0).catchError((_) {}),
    );
    unawaited(SystemChrome.setPreferredOrientations(const []));
    unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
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
    if (_screenLocked) return;
    _armHide();
    _engine.send(_engine.playing ? 'pause' : 'play');
  }

  void _seek(int ms) {
    _armHide();
    _engine.send('seek', ms.clamp(0, _engine.duration.inMilliseconds));
  }

  void _toggleOrientation() {
    setState(() => _landscape = !_landscape);
    if (_landscape) {
      unawaited(
        SystemChrome.setPreferredOrientations(const [
          DeviceOrientation.landscapeLeft,
          DeviceOrientation.landscapeRight,
        ]),
      );
    } else {
      unawaited(
        SystemChrome.setPreferredOrientations(const [
          DeviceOrientation.portraitUp,
        ]),
      );
    }
    _armHide();
  }

  void _onLongPressStart(LongPressStartDetails _) {
    if (_screenLocked || _switching || _engine.failure != null) return;
    _preBoostSpeed = _engine.speed;
    unawaited(_engine.send('speed', 2.0));
    _showHud('2.0× 倍速播放中', autoClear: false);
  }

  void _onLongPressEnd(LongPressEndDetails _) {
    final prev = _preBoostSpeed;
    if (prev == null) return;
    _preBoostSpeed = null;
    unawaited(_engine.send('speed', prev));
    if (mounted) setState(() => _hudText = null);
  }

  void _onHorizontalDragStart(DragStartDetails _) {
    if (_screenLocked || _switching || !_engine.seekable) return;
    final total = _engine.duration.inMilliseconds;
    if (total <= 0) return;
    _hide?.cancel();
    final cur = _engine.position.inMilliseconds.toDouble();
    setState(() {
      _dragOrigin = cur;
      _drag = cur;
    });
  }

  void _onHorizontalDragUpdate(DragUpdateDetails details) {
    final cur = _drag;
    final origin = _dragOrigin;
    final total = _engine.duration.inMilliseconds.toDouble();
    if (cur == null || origin == null || total <= 0) return;
    final width = MediaQuery.sizeOf(context).width.clamp(240.0, 1400.0);
    // Full screen width sweep = up to 90 seconds (or full duration if shorter).
    final spanMs = total < 90000 ? total : 90000.0;
    final next = (cur + (details.delta.dx / width) * spanMs).clamp(0.0, total);
    final deltaSec = ((next - origin) / 1000.0).round();
    final sign = deltaSec >= 0 ? '+' : '';
    setState(() {
      _drag = next;
      _hudText =
          '${clock(Duration(milliseconds: next.round()))} / ${clock(_engine.duration)} ($sign${deltaSec}s)';
    });
  }

  void _onHorizontalDragEnd(DragEndDetails _) {
    final target = _drag;
    if (target == null) return;
    _seek(target.round());
    setState(() {
      _drag = null;
      _dragOrigin = null;
      _hudText = null;
    });
  }

  Future<void> _onVerticalDragStart(DragStartDetails details) async {
    if (_screenLocked || _switching) return;
    final width = MediaQuery.sizeOf(context).width;
    _verticalIsLeft = details.localPosition.dx < width / 2;
    try {
      final current = await _deviceChannel.invokeMethod<double>(
        _verticalIsLeft ? 'getBrightness' : 'getVolume',
      );
      if (current != null && mounted) {
        if (_verticalIsLeft) {
          _brightness = current;
        } else {
          _volume = current;
        }
      }
    } catch (_) {
      // Ignore on test hosts without native channel.
    }
  }

  void _onVerticalDragUpdate(DragUpdateDetails details) {
    if (_screenLocked || _switching) return;
    final height = MediaQuery.sizeOf(context).height.clamp(240.0, 1400.0);
    final delta = -details.delta.dy / (height * 0.65);
    if (_verticalIsLeft) {
      _brightness = (_brightness + delta).clamp(0.02, 1.0);
      unawaited(
        _deviceChannel
            .invokeMethod<void>('setBrightness', _brightness)
            .catchError((_) {}),
      );
      _showHud('亮度 ${(_brightness * 100).round()}%');
    } else {
      _volume = (_volume + delta).clamp(0.0, 1.0);
      unawaited(
        _deviceChannel
            .invokeMethod<void>('setVolume', _volume)
            .catchError((_) {}),
      );
      _showHud('音量 ${(_volume * 100).round()}%');
    }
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
              const Text('画面比例'),
              Wrap(
                spacing: 8,
                children: [
                  for (final mode in _ResizeMode.values)
                    ChoiceChip(
                      label: Text(mode.label),
                      selected: _resizeMode == mode,
                      onSelected: (_) => Navigator.pop(ctx, mode),
                    ),
                ],
              ),
              const SizedBox(height: 18),
              const Text('播放速度'),
              Wrap(
                spacing: 6,
                children: [
                  for (final rate in <double>[0.5, 0.75, 1, 1.25, 1.5, 2, 3])
                    ChoiceChip(
                      label: Text('$rate×'),
                      selected: rate == engine.speed,
                      onSelected: (_) => Navigator.pop(ctx, rate),
                    ),
                ],
              ),
              if (!widget.file.isPrivate) ...[
                const SizedBox(height: 12),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('后台纯音频播放'),
                  subtitle: const Text('仅普通/NAS 视频可用；锁定或切换空间仍会立即停止'),
                  value: _backgroundAudio,
                  onChanged: (v) {
                    setState(() => _backgroundAudio = v);
                    Navigator.pop(ctx);
                  },
                ),
              ],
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
    if (choice is _ResizeMode) {
      setState(() => _resizeMode = choice);
      await engine.send('resize', choice.wire);
    }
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
            key: const Key('player_gesture_layer'),
            behavior: HitTestBehavior.opaque,
            onTap: () {
              setState(() => _visible = !_visible);
              _armHide();
            },
            onDoubleTap: (_switching || _screenLocked) ? null : _toggle,
            onLongPressStart: _onLongPressStart,
            onLongPressEnd: _onLongPressEnd,
            onHorizontalDragStart: _onHorizontalDragStart,
            onHorizontalDragUpdate: _onHorizontalDragUpdate,
            onHorizontalDragEnd: _onHorizontalDragEnd,
            onVerticalDragStart: _onVerticalDragStart,
            onVerticalDragUpdate: _onVerticalDragUpdate,
          ),
          if (_hudText != null)
            IgnorePointer(
              child: Center(
                child: Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 18,
                    vertical: 10,
                  ),
                  decoration: BoxDecoration(
                    color: Colors.black87,
                    borderRadius: BorderRadius.circular(24),
                  ),
                  child: Text(
                    _hudText!,
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: Colors.white,
                    ),
                  ),
                ),
              ),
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
          if (_visible && _screenLocked && !_switching && engine.failure == null)
            SafeArea(
              child: Align(
                alignment: Alignment.centerLeft,
                child: Padding(
                  padding: const EdgeInsets.only(left: 20),
                  child: IconButton.filled(
                    tooltip: '解除锁屏',
                    icon: const Icon(Icons.lock_open_rounded),
                    onPressed: () {
                      setState(() {
                        _screenLocked = false;
                        _visible = true;
                      });
                      _armHide();
                    },
                  ),
                ),
              ),
            ),
          if (_visible && !_screenLocked && !_switching && engine.failure == null) ...[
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
                        if (!widget.file.isPrivate)
                          IconButton(
                            tooltip: '画中画',
                            onPressed: _enterPip,
                            icon: const Icon(
                              Icons.picture_in_picture_alt_rounded,
                            ),
                          ),
                        IconButton(
                          tooltip: '锁屏防误触',
                          onPressed: () => setState(() {
                            _screenLocked = true;
                            _visible = true;
                          }),
                          icon: const Icon(Icons.lock_outline_rounded),
                        ),
                        IconButton(
                          tooltip: '横竖屏切换',
                          onPressed: _toggleOrientation,
                          icon: const Icon(Icons.screen_rotation_rounded),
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
