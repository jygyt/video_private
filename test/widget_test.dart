import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/library/library.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;

VaultService _unlockedVault() => FakeVaultService(
  statusState: VaultStoreStatus.ready,
  displayName: '测试空间',
  password: 'test',
  startUnlocked: true,
);

class TestEngine extends VideoEngine {
  TestEngine(
    this.type,
    super.file,
    super.position,
    super.playing,
    super.speed,
  ) {
    duration = const Duration(minutes: 2);
    seekable = true;
    loading = false;
  }

  @override
  final Engine type;
  bool released = false;

  @override
  Widget surface() => const SizedBox.expand();

  @override
  Future<void> command(String action, [Object? value]) async {
    if (action == 'play') playing = true;
    if (action == 'seek') position = Duration(milliseconds: value as int);
    publish();
  }

  @override
  Future<void> release() async {
    released = true;
  }
}

void main() {
  const video = LocalVideo('content://media/1', 'Demo.MKV', 1 << 30);
  const second = LocalVideo('content://media/2', 'Demo.MKV', null);

  test('format routing handles mixed case and unknown extensions', () {
    expect(EngineRouter.initial(video), Engine.media3);
    for (final name in ['sample.RMVB', 'x.avi', 'x.ASF', 'x.flv']) {
      expect(
        EngineRouter.initial(LocalVideo(video.uri, name, null)),
        Engine.mpv,
      );
    }
    expect(
      EngineRouter.initial(LocalVideo(video.uri, 'movie', null)),
      Engine.media3,
    );
  });

  test('fallback only for an unsupported format in automatic mode', () {
    for (final engine in Engine.values) {
      for (final error in ['failed', 'permission', 'unsupported', null]) {
        for (final automatic in [true, false]) {
          expect(
            EngineRouter.canFallback(engine, error, automatic: automatic),
            engine == Engine.media3 && error == 'unsupported' && automatic,
          );
        }
      }
    }
  });

  test(
    'library keys by URI, resets finished items and forgets progress on clear',
    () {
      final scope = ProviderContainer();
      addTearDown(scope.dispose);
      final library = scope.read(libraryProvider.notifier);
      library.add([video, second, video]);
      expect(scope.read(libraryProvider), [video, second]);
      const duration = Duration(minutes: 3);
      library.remember(video, const Duration(minutes: 1), duration);
      expect(library.resume(video), const Duration(minutes: 1));
      expect(library.resume(second), Duration.zero);
      library.remember(video, duration, duration);
      expect(library.resume(video), Duration.zero);
      library.remember(video, const Duration(seconds: 4), duration);
      library.clear();
      expect(library.resume(video), Duration.zero);
      expect(scope.read(libraryProvider), isEmpty);
    },
  );

  test('long movies and missing metadata display safely', () {
    expect(clock(const Duration(seconds: 3661)), '01:01:01');
    expect(clock(Duration.zero), '00:00');
    expect(video.details, contains('1.00 GB'));
    expect(second.details, 'MKV');
  });

  const channel = MethodChannel('vp/files');
  testWidgets('picker filters non-content sources and forwards picker mode', (
    tester,
  ) async {
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      expect(call.method, 'pick');
      expect(call.arguments, {'all': true});
      return [
        {'uri': 'https://example.org/file.mp4'},
        {'uri': 'file:///test'},
        {'uri': video.uri, 'name': video.name, 'size': video.size},
      ];
    });
    final result = await StorageAccessService().pick(all: true);
    expect(result.single.uri, video.uri);
  });

  testWidgets('small screen, cancel, batch select and clear without deleting', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(340, 630));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    var calls = 0;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      expect(call.method, 'pick');
      if (++calls == 1) return [];
      return [
        {'uri': video.uri, 'name': video.name},
        {'uri': second.uri, 'name': '另一个.mp4'},
      ];
    });
    await tester.pumpWidget(
      ProviderScope(
        overrides: [vaultServiceProvider.overrideWithValue(_unlockedVault())],
        child: const VideoPrivate(),
      ),
    );
    await tester.pumpAndSettle();
    for (var i = 0; i < 2; i++) {
      await tester.ensureVisible(find.text('选择视频'));
      await tester.tap(find.text('选择视频'));
      await tester.pumpAndSettle();
    }
    expect(find.text(video.name), findsOneWidget);
    expect(find.text('另一个.mp4'), findsOneWidget);
    await tester.tap(find.text('清空列表'));
    await tester.pumpAndSettle();
    expect(find.text('播放本地视频'), findsOneWidget);
    expect(calls, 2);
  });

  testWidgets(
    'picker permission failure is recoverable, no raw path disclosure',
    (tester) async {
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
        call,
      ) async {
        throw PlatformException(
          code: 'unreadable',
          message: 'sensitive_filename',
        );
      });
      await tester.pumpWidget(
      ProviderScope(
        overrides: [vaultServiceProvider.overrideWithValue(_unlockedVault())],
        child: const VideoPrivate(),
      ),
    );
      await tester.pumpAndSettle();
      await tester.tap(find.text('选择视频'));
      await tester.pumpAndSettle();
      expect(find.textContaining('无法读取'), findsOneWidget);
      expect(find.textContaining('sensitive_filename'), findsNothing);
      expect(find.text('选择视频'), findsOneWidget);
    },
  );

  testWidgets('single file: pause, seek, one fallback, exit and resume', (
    tester,
  ) async {
    final players = <TestEngine>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      channel,
      (call) async => [
        {'uri': video.uri, 'name': video.name},
      ],
    );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          vaultServiceProvider.overrideWithValue(_unlockedVault()),
          engineFactory.overrideWithValue((type, file, position, play, speed) {
            final player = TestEngine(type, file, position, play, speed);
            players.add(player);
            return player;
          }),
        ],
        child: const VideoPrivate(),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('选择视频'));
    await tester.pumpAndSettle();
    expect(players.single.type, Engine.media3);
    await tester.tap(find.byTooltip('暂停'));
    await tester.pump();
    expect(players.single.playing, isFalse);
    await tester.tap(find.byTooltip('前进 10 秒'));
    await tester.pump();
    expect(players.single.position.inSeconds, 10);
    await tester.tap(find.byTooltip('播放'));
    await tester.pump();
    players.first.fail('unsupported');
    await tester.pumpAndSettle();
    expect(players.first.released, isTrue);
    expect(players.last.type, Engine.mpv);
    expect(players.last.position.inSeconds, 10);
    players.last.fail('unsupported');
    await tester.pumpAndSettle();
    expect(players.length, 2);
    await tester.tap(find.text('返回列表'));
    await tester.pumpAndSettle();
    expect(players.last.released, isTrue);
    expect(find.textContaining('继续播放 00:10'), findsOneWidget);
    await tester.tap(find.text(video.name));
    await tester.pumpAndSettle();
    expect(players.last.position.inSeconds, 10);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
  });
}
