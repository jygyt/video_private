import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart';

class _RecordingEngine extends VideoEngine {
  _RecordingEngine(
    this._type,
    super.file,
    super.position,
    super.playing,
    super.speed,
  ) {
    loading = false;
    seekable = true;
    duration = const Duration(minutes: 2);
    mediaInfo = _type == Engine.media3
        ? const MediaInfo(
            decoder: 'OMX.hisi.video.decoder.hevc',
            width: 3840,
            height: 2160,
            fps: 24.0,
            videoCodec: 'HEVC',
            audioCodec: 'AAC',
            hdr: 'HDR10 (PQ / BT.2020)',
          )
        : const MediaInfo(
            decoder: 'libmpv',
            width: 3840,
            height: 2160,
            fps: 24.0,
            videoCodec: 'HEVC',
            audioCodec: 'AAC',
            hdr: 'MPV（HDR 输出未确认）',
          );
  }

  final Engine _type;
  final List<(String, Object?)> sentCommands = [];

  @override
  Engine get type => _type;

  @override
  Widget surface() => const SizedBox.expand();

  @override
  Future<void> command(String action, [Object? value]) async {
    sentCommands.add((action, value));
    if (action == 'play') playing = true;
    if (action == 'pause') playing = false;
    publish();
  }

  void triggerCompleted() {
    completed = true;
    playing = false;
    position = duration;
    publish();
  }

  @override
  Future<void> release() async {}
}

void main() {
  testWidgets(
    'Player advanced: decoder/HDR info HUD, subtitle scale/delay, prev/next queue, and auto-next',
    (tester) async {
      final createdEngines = <_RecordingEngine>[];
      final fakeVault = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '影院',
        password: 'Pass#1',
        startUnlocked: true,
      );
      fakeVault.vaultItems.addAll([
        const VaultItem(
          id: 'ep-1',
          name: 'Episode_01.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 200 * 1024 * 1024,
          durationMs: 120000,
          width: 3840,
          height: 2160,
          subtitleCount: 1,
          hasThumbnail: false,
          createdAt: 2000,
        ),
        const VaultItem(
          id: 'ep-2',
          name: 'Episode_02.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 220 * 1024 * 1024,
          durationMs: 120000,
          width: 3840,
          height: 2160,
          subtitleCount: 1,
          hasThumbnail: false,
          createdAt: 1000,
        ),
      ]);

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fakeVault),
            engineFactory.overrideWithValue((
              type,
              file,
              position,
              play,
              speed,
            ) {
              final e = _RecordingEngine(type, file, position, play, speed);
              createdEngines.add(e);
              return e;
            }),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Open Episode_01 from Private Vault tab (creates a 2-episode queue).
      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Episode_01.mkv'));
      await tester.pumpAndSettle();

      expect(find.text('Episode_01.mkv'), findsOneWidget);
      expect(createdEngines.length, 1);

      // 1. Toggle decoder & HDR info overlay.
      await tester.tap(find.byKey(const Key('player_info_btn')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('player_info_overlay')), findsOneWidget);
      expect(find.textContaining('OMX.hisi.video.decoder.hevc'), findsOneWidget);
      expect(find.textContaining('HDR10 (PQ / BT.2020)'), findsOneWidget);
      expect(find.textContaining('第 1 / 2 集'), findsOneWidget);

      // 2. Subtitle font scale applies live on Media3.
      await tester.tap(find.byTooltip('播放设置'));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.byKey(const Key('sub_scale_1.5')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('sub_scale_1.5')));
      await tester.pumpAndSettle();
      expect(
        createdEngines.last.sentCommands.any(
          (cmd) => cmd.$1 == 'subtitleScale' && cmd.$2 == 1.5,
        ),
        isTrue,
      );

      // 3. Subtitle delay on Media3 cleanly switches to MPV and applies offset.
      await tester.tap(find.byTooltip('播放设置'));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.byKey(const Key('sub_delay_plus')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('sub_delay_plus')));
      await tester.pumpAndSettle();
      expect(createdEngines.last.type, Engine.mpv);
      expect(
        createdEngines.last.sentCommands.any(
          (cmd) => cmd.$1 == 'subtitleDelay' && cmd.$2 == 500,
        ),
        isTrue,
      );

      // 4. Trigger playback completion -> automatically advances to Episode_02 and revokes old stream!
      final firstStreamId = createdEngines.first.file.streamId;
      createdEngines.last.triggerCompleted();
      await tester.pumpAndSettle();

      expect(find.text('Episode_02.mkv'), findsOneWidget);
      expect(fakeVault.revokedStreams, contains(firstStreamId));
      expect(find.textContaining('第 2 / 2 集'), findsOneWidget);

      // 5. Previous button jumps back to Episode_01.
      await tester.tap(find.byKey(const Key('player_prev_btn')));
      await tester.pumpAndSettle();
      expect(find.text('Episode_01.mkv'), findsOneWidget);
    },
  );
}
