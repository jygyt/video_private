import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/auth_controller.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/nas/nas_service.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;

class FakeNasService implements NasService {
  final List<NasServer> servers = [];
  final Map<String, List<NasEntry>> directories = {};
  int saveCalls = 0;
  int browseCalls = 0;
  int grantCalls = 0;

  @override
  Future<List<NasServer>> listServers(String sessionId) async =>
      List.of(servers);

  @override
  Future<NasServer> saveServer({
    required String sessionId,
    required NasServer server,
    String password = '',
  }) async {
    saveCalls++;
    final saved = NasServer(
      id: server.id.isEmpty ? 'nas-${servers.length + 1}' : server.id,
      name: server.name,
      protocol: server.protocol,
      baseUrl: server.baseUrl,
      shareName: server.shareName,
      domain: server.domain,
      username: server.username,
      hasPassword: password.isNotEmpty || server.hasPassword,
      allowPlaintextNoAuth: server.allowPlaintextNoAuth,
      trustedCertSha256: server.trustedCertSha256,
    );
    servers.removeWhere((e) => e.id == saved.id);
    servers.insert(0, saved);
    return saved;
  }

  @override
  Future<void> deleteServer({
    required String sessionId,
    required String serverId,
  }) async {
    servers.removeWhere((e) => e.id == serverId);
  }

  @override
  Future<List<NasEntry>> browse({
    required String sessionId,
    required String serverId,
    String subPath = '',
  }) async {
    browseCalls++;
    return directories[subPath] ?? const [];
  }

  @override
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String serverId,
    required NasEntry entry,
  }) async {
    grantCalls++;
    return VaultPlaybackGrant(
      itemId: 'nas:$serverId:${entry.path}',
      streamId: 'nas-stream-1',
      media3Uri: 'nas://$sessionId/nas-stream-1',
      media3Subtitles: const [],
      mpvUrl: 'http://127.0.0.1:49999/stream/nas-stream-1',
      mpvToken: 'b' * 64,
      mpvSubtitles: const [],
      name: entry.name,
      ext: entry.ext,
      mime: entry.mime,
      size: entry.size,
      durationMs: 0,
    );
  }
}

class _Phase3TestEngine extends VideoEngine {
  _Phase3TestEngine(
    this.type,
    super.file,
    super.position,
    super.playing,
    super.speed,
  ) {
    duration = const Duration(minutes: 5);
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
    if (action == 'pause') playing = false;
    if (action == 'play') playing = true;
    publish();
  }

  @override
  Future<void> release() async {
    released = true;
  }
}

void main() {
  testWidgets(
    'Phase 3: add NAS server, browse folder, stream via nas://, allow PiP/bg-audio on NAS, and stop on lock (N02)',
    (tester) async {
      final vaultFake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '影院',
        password: 'Pass#3',
        startUnlocked: true,
      );
      final nasFake = FakeNasService();
      nasFake.directories[''] = const [
        NasEntry(
          path: 'SciFi/',
          name: 'SciFi',
          isDirectory: true,
          size: 0,
          ext: '',
          mime: 'inode/directory',
        ),
      ];
      nasFake.directories['SciFi/'] = const [
        NasEntry(
          path: 'SciFi/Dune.4K.mkv',
          name: 'Dune.4K.mkv',
          isDirectory: false,
          size: 1024 * 1024 * 900,
          ext: 'mkv',
          mime: 'video/x-matroska',
          subtitles: [
            NasSubtitle(path: 'SciFi/Dune.4K.ass', name: 'Dune.4K.ass', format: 'ass'),
          ],
        ),
      ];
      final engines = <_Phase3TestEngine>[];

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(vaultFake),
            nasServiceProvider.overrideWithValue(nasFake),
            engineFactory.overrideWithValue((type, file, pos, play, speed) {
              final e = _Phase3TestEngine(type, file, pos, play, speed);
              engines.add(e);
              return e;
            }),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Switch to NAS tab and add a WebDAV server.
      await tester.tap(find.text('NAS'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('nas_add_server_btn')));
      await tester.pumpAndSettle();

      await tester.enterText(find.byKey(const Key('nas_name_input')), '家里群晖');
      await tester.enterText(
        find.byKey(const Key('nas_url_input')),
        'https://192.168.1.10:5006/movies',
      );
      await tester.tap(find.byKey(const Key('nas_save_submit')));
      await tester.pumpAndSettle();
      expect(nasFake.saveCalls, 1);
      expect(find.text('家里群晖'), findsOneWidget);

      // Browse into server -> SciFi -> Dune.4K.mkv.
      await tester.tap(find.text('家里群晖'));
      await tester.pumpAndSettle();
      expect(find.text('SciFi'), findsOneWidget);
      await tester.tap(find.text('SciFi'));
      await tester.pumpAndSettle();
      expect(find.text('Dune.4K.mkv'), findsOneWidget);

      await tester.tap(find.text('Dune.4K.mkv'));
      await tester.pumpAndSettle();
      expect(nasFake.grantCalls, 1);
      expect(engines, hasLength(1));
      expect(engines.single.file.uri, startsWith('nas://'));
      expect(engines.single.file.isPrivate, isFalse);

      // Non-private NAS playback exposes PiP button & background audio toggle (N02).
      expect(find.byTooltip('画中画'), findsOneWidget);
      await tester.tap(find.byTooltip('播放设置'));
      await tester.pumpAndSettle();
      expect(find.text('后台纯音频播放'), findsOneWidget);
      await tester.ensureVisible(find.text('后台纯音频播放'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('后台纯音频播放'));
      await tester.pumpAndSettle();

      // Explicit lock still stops NAS playback and returns to login gate (N02).
      final container = ProviderScope.containerOf(
        tester.element(find.byType(VideoPrivate)),
      );
      await container.read(authProvider.notifier).lockNow();
      await tester.pumpAndSettle();
      expect(engines.single.released, isTrue);
      expect(find.byKey(const Key('login_password')), findsOneWidget);
    },
  );

  testWidgets(
    'N02: private .vpriv playback strictly hides PiP button and background audio toggle',
    (tester) async {
      final vaultFake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '影院',
        password: 'Pass#3',
        startUnlocked: true,
      );
      vaultFake.vaultItems.add(
        const VaultItem(
          id: 'priv-1',
          name: 'secret.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 1024 * 1024 * 20,
          durationMs: 60000,
          width: 1920,
          height: 1080,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 1798614000000,
        ),
      );
      final engines = <_Phase3TestEngine>[];

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(vaultFake),
            engineFactory.overrideWithValue((type, file, pos, play, speed) {
              final e = _Phase3TestEngine(type, file, pos, play, speed);
              engines.add(e);
              return e;
            }),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('secret.mkv'));
      await tester.pumpAndSettle();

      expect(engines.single.file.isPrivate, isTrue);
      expect(find.byTooltip('画中画'), findsNothing);
      await tester.tap(find.byTooltip('播放设置'));
      await tester.pumpAndSettle();
      expect(find.text('后台纯音频播放'), findsNothing);
    },
  );
}
