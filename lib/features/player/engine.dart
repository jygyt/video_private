import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/rendering.dart' show PlatformViewHitTestBehavior;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:media_kit/media_kit.dart' as mpv;
import 'package:media_kit_video/media_kit_video.dart';

import '../library/library.dart';

enum Engine {
  media3('Media3'),
  mpv('MPV');

  const Engine(this.label);
  final String label;
}

class EngineRouter {
  static Engine initial(LocalVideo video) =>
      const {'avi', 'rmvb', 'rm', 'flv', 'wmv', 'asf'}.contains(video.extension)
      ? Engine.mpv
      : Engine.media3;

  static bool canFallback(
    Engine engine,
    String? error, {
    required bool automatic,
  }) => automatic && engine == Engine.media3 && error == 'unsupported';
}

typedef Track = ({String id, String label, bool subtitle, bool selected});

abstract class VideoEngine extends ChangeNotifier {
  VideoEngine(this.file, this.position, this.playing, this.speed);
  final LocalVideo file;
  Duration position, duration = Duration.zero;
  bool playing, loading = true, seekable = false, closed = false;
  double speed;
  String? failure;
  List<Track> tracks = [];
  Engine get type;
  Widget surface();
  Future<void> command(String action, [Object? value]);
  Future<void> release();

  void publish() {
    if (!closed) notifyListeners();
  }

  void fail([String code = 'failed']) {
    failure = code;
    loading = playing = false;
    publish();
  }

  Future<void> send(String action, [Object? value]) async {
    if (closed) return;
    if (action == 'speed') speed = value as double;
    if (action == 'pause') playing = false;
    try {
      await command(action, value);
    } catch (_) {
      if (!closed) fail();
    }
  }

  Future<void> close() async {
    if (closed) return;
    closed = true;
    try {
      await release();
    } on MissingPluginException {
      // A disposed Android platform view has already released its player.
    } finally {
      super.dispose();
    }
  }
}

class Media3Engine extends VideoEngine {
  Media3Engine(super.file, super.position, super.playing, super.speed);
  @override
  Engine get type => Engine.media3;
  MethodChannel? _channel;

  void _attach(int id) {
    if (closed) return;
    final channel = _channel = MethodChannel('vp/player/$id');
    channel.setMethodCallHandler((call) async {
      if (closed || failure != null) return;
      switch (call.method) {
        case 'failure':
          fail(call.arguments as String);
          return;
        case 'state':
          final data = call.arguments as Map;
          position = Duration(milliseconds: data['position']);
          duration = Duration(milliseconds: data['duration']);
          playing = data['playing'];
          loading = data['loading'];
          seekable = data['seekable'];
        case 'tracks':
          tracks = [
            for (final row in call.arguments as List)
              (
                id: row['id'] as String,
                label: row['label'] as String,
                subtitle: row['kind'] == 'text',
                selected: row['selected'] as bool,
              ),
          ];
      }
      publish();
    });
    send('open', {
      'uri': file.uri,
      'ms': position.inMilliseconds,
      'play': playing,
      'speed': speed,
      if (file.media3Subtitles.isNotEmpty)
        'subtitles': [
          for (final sub in file.media3Subtitles) sub.toMedia3Map(),
        ],
    });
  }

  @override
  Widget surface() => PlatformViewLink(
    viewType: 'vp/surface',
    surfaceFactory: (_, controller) => AndroidViewSurface(
      controller: controller as AndroidViewController,
      gestureRecognizers: const <Factory<OneSequenceGestureRecognizer>>{},
      hitTestBehavior: PlatformViewHitTestBehavior.opaque,
    ),
    onCreatePlatformView: (params) =>
        PlatformViewsService.initExpensiveAndroidView(
            id: params.id,
            viewType: params.viewType,
            layoutDirection: TextDirection.ltr,
            onFocus: () => params.onFocusChanged(true),
          )
          ..addOnPlatformViewCreatedListener(params.onPlatformViewCreated)
          ..addOnPlatformViewCreatedListener(_attach)
          ..create(),
  );

  @override
  Future<void> command(String action, [Object? value]) async {
    await _channel?.invokeMethod<void>(action, value);
  }

  @override
  Future<void> release() async {
    _channel?.setMethodCallHandler(null);
    await command('close');
  }
}

class MpvEngine extends VideoEngine {
  MpvEngine(super.file, super.position, super.playing, super.speed) {
    mpv.MediaKit.ensureInitialized();
    final allowLoopback = file.isPrivate &&
        file.mpvUrl != null &&
        Uri.tryParse(file.mpvUrl!)?.host == '127.0.0.1';
    _player = mpv.Player(
      configuration: mpv.PlayerConfiguration(
        protocolWhitelist: allowLoopback
            ? const ['fd', 'file', 'pipe', 'data', 'http', 'tcp']
            : const ['fd', 'file', 'pipe', 'data'],
      ),
    );
    _controller = VideoController(_player);
    final stream = _player.stream;
    for (final event in <Stream<dynamic>>[
      stream.duration,
      stream.playing,
      stream.position,
      stream.buffering,
      stream.completed,
      stream.tracks,
      stream.track,
    ]) {
      _subscriptions.add(event.listen((_) => _sync()));
    }
    _subscriptions.add(
      stream.error.listen((_) {
        if (!closed && _player.state.duration == Duration.zero) fail();
      }),
    );
    unawaited(send('open'));
  }

  late final mpv.Player _player;
  late final VideoController _controller;
  final _subscriptions = <StreamSubscription<dynamic>>[];
  BoxFit _fit = BoxFit.contain;
  @override
  Engine get type => Engine.mpv;

  void _sync() {
    if (closed || failure != null) return;
    final s = _player.state;
    playing = s.playing && !s.completed;
    loading = s.buffering;
    if (s.duration > Duration.zero) {
      position = s.completed ? s.duration : s.position;
      duration = s.duration;
      seekable = true;
    }
    tracks = [
      for (final t in s.tracks.audio)
        if (!{'auto', 'no'}.contains(t.id))
          (
            id: 'a:${t.id}',
            label: t.title ?? t.language ?? t.codec ?? '#${t.id}',
            subtitle: false,
            selected: t == s.track.audio,
          ),
      for (final t in s.tracks.subtitle)
        if (!{'auto', 'no'}.contains(t.id))
          (
            id: 's:${t.id}',
            label: t.title ?? t.language ?? t.codec ?? '#${t.id}',
            subtitle: true,
            selected: t == s.track.subtitle,
          ),
    ];
    publish();
  }

  @override
  Widget surface() =>
      Video(controller: _controller, controls: NoVideoControls, fit: _fit);

  @override
  Future<void> command(String action, [Object? value]) async {
    switch (action) {
      case 'open':
        if (file.isPrivate) {
          final url = file.mpvUrl;
          final token = file.mpvToken;
          if (url == null ||
              token == null ||
              Uri.tryParse(url)?.host != '127.0.0.1') {
            fail();
            return;
          }
          await _player.open(
            mpv.Media(
              url,
              start: position,
              httpHeaders: {'X-Stream-Token': token},
            ),
            play: playing,
          );
        } else {
          await _player.open(
            mpv.Media(file.uri, start: position),
            play: playing,
          );
        }
        if (!closed) await _player.setRate(speed);
      case 'pause':
        await _player.pause();
      case 'play':
        if (_player.state.completed) await _player.seek(Duration.zero);
        if (!closed) await _player.play();
      case 'speed':
        await _player.setRate(speed);
      case 'resize':
        _fit = switch (value as String?) {
          'fill' => BoxFit.cover,
          'stretch' => BoxFit.fill,
          _ => BoxFit.contain,
        };
        publish();
      case 'seek':
        await _player.seek(Duration(milliseconds: value as int));
      case 'track':
        final id = value as String;
        if (id == 'off') {
          await _player.setSubtitleTrack(mpv.SubtitleTrack.no());
        } else if (id.startsWith('a:')) {
          await _player.setAudioTrack(
            _player.state.tracks.audio.firstWhere(
              (t) => t.id == id.substring(2),
            ),
          );
        } else {
          await _player.setSubtitleTrack(
            _player.state.tracks.subtitle.firstWhere(
              (t) => t.id == id.substring(2),
            ),
          );
        }
    }
  }

  @override
  Future<void> release() async {
    for (final subscription in _subscriptions) {
      await subscription.cancel();
    }
    await _player.dispose();
  }
}
