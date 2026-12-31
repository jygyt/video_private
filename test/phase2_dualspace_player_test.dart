import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;

class _CinemaTestEngine extends VideoEngine {
  _CinemaTestEngine(
    this.type,
    super.file,
    super.position,
    super.playing,
    super.speed,
  ) {
    duration = const Duration(minutes: 4);
    seekable = true;
    loading = false;
  }

  @override
  final Engine type;
  String? lastResizeMode;
  final List<double> speedHistory = [];

  @override
  Widget surface() => const SizedBox.expand();

  @override
  Future<void> command(String action, [Object? value]) async {
    if (action == 'speed') speedHistory.add(value as double);
    if (action == 'resize') lastResizeMode = value as String;
    if (action == 'pause') playing = false;
    if (action == 'play') playing = true;
    if (action == 'seek') position = Duration(milliseconds: value as int);
    publish();
  }

  @override
  Future<void> release() async {}
}

void main() {
  testWidgets(
    'A04: real space can configure decoy password; decoy space hides decoy management completely',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '本地影院',
        password: 'RealPassword#1',
        startUnlocked: true,
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Open Settings in REAL space -> decoy management is visible.
      await tester.tap(find.byTooltip('安全与设置'));
      await tester.pumpAndSettle();
      expect(find.text('伪装空间管理'), findsOneWidget);

      await tester.tap(find.text('伪装空间管理'));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('decoy_real_password')),
        'RealPassword#1',
      );
      await tester.enterText(
        find.byKey(const Key('decoy_new_password')),
        'DecoyGuest#2',
      );
      await tester.enterText(
        find.byKey(const Key('decoy_confirm_password')),
        'DecoyGuest#2',
      );
      await tester.tap(find.byKey(const Key('decoy_save_submit')));
      await tester.pumpAndSettle();
      expect(fake.decoyPassword, 'DecoyGuest#2');

      // Lock and unlock with DECOY password.
      await tester.ensureVisible(find.text('立即锁定'));
      await tester.tap(find.text('立即锁定'));
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const Key('login_password')),
        'DecoyGuest#2',
      );
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();

      // Open Settings in DECOY space -> ZERO decoy management or second-space clues!
      await tester.tap(find.byTooltip('安全与设置'));
      await tester.pumpAndSettle();
      expect(find.text('伪装空间管理'), findsNothing);
      expect(find.textContaining('伪装'), findsNothing);
    },
  );

  testWidgets(
    'I05: external share videos require unlock first and import copy-only into active space',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '本地影院',
        password: 'RealPassword#1',
        startUnlocked: false,
      );
      fake.pendingShares = 2;

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Locked gate must NOT expose share import banner before unlock.
      expect(find.textContaining('外部分享'), findsNothing);

      await tester.enterText(
        find.byKey(const Key('login_password')),
        'RealPassword#1',
      );
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();

      // Unlocked space shows pending share banner and imports on confirm.
      expect(find.textContaining('收到 2 个外部分享视频'), findsOneWidget);
      await tester.tap(find.byKey(const Key('import_shared_videos_btn')));
      await tester.pumpAndSettle();
      expect(fake.importSharesCalls, 1);
      expect(find.textContaining('已入库 2 项'), findsOneWidget);
    },
  );

  testWidgets(
    'Cinema PlayerPage supports screen lock, aspect ratio resize, and long-press 2x speed',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '本地影院',
        password: 'RealPassword#1',
        startUnlocked: true,
      );
      final engines = <_CinemaTestEngine>[];
      const filesChannel = MethodChannel('vp/files');
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        filesChannel,
        (_) async => [
          {'uri': 'content://media/55', 'name': 'cinema_4k.mkv'},
        ],
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fake),
            engineFactory.overrideWithValue((type, file, pos, play, speed) {
              final e = _CinemaTestEngine(type, file, pos, play, speed);
              engines.add(e);
              return e;
            }),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.text('选择视频'));
      await tester.pumpAndSettle();
      expect(engines, hasLength(1));

      // Lock screen hides controls and leaves unlock button.
      await tester.tap(find.byTooltip('锁屏防误触'));
      await tester.pump();
      expect(find.byTooltip('播放设置'), findsNothing);
      expect(find.byTooltip('解除锁屏'), findsOneWidget);

      await tester.tap(find.byTooltip('解除锁屏'));
      await tester.pump();
      expect(find.byTooltip('播放设置'), findsOneWidget);

      // Change aspect ratio via Player settings sheet.
      await tester.tap(find.byTooltip('播放设置'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('铺满'));
      await tester.pumpAndSettle();
      expect(engines.single.lastResizeMode, 'fill');

      // Long-press on open video canvas boosts to 2.0x and restores 1.0x on release.
      final rect = tester.getRect(find.byKey(const Key('player_gesture_layer')));
      final gesture = await tester.startGesture(
        Offset(rect.left + 80, rect.top + 140),
      );
      await tester.pump(const Duration(milliseconds: 600));
      expect(engines.single.speed, 2.0);
      await gesture.up();
      await tester.pump();
      expect(engines.single.speed, 1.0);
    },
  );

  testWidgets('interrupted operations are not labelled as a crash stack', (
    tester,
  ) async {
    final fake = FakeVaultService(statusState: VaultStoreStatus.ready)
      ..debugCrashText =
          '[上次运行轨迹]\n19:15:46 | SCANNER_START id=1 folderMode=false';
    await tester.pumpWidget(
      ProviderScope(
        overrides: [vaultServiceProvider.overrideWithValue(fake)],
        child: const VideoPrivate(),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('异常或中断记录（Debug 已脱敏）'), findsOneWidget);
    expect(find.text('上次崩溃堆栈（Debug 已脱敏）'), findsNothing);
    await tester.tap(find.text('关闭'));
    await tester.pumpAndSettle();
  });

  testWidgets(
    'Debug crash popup appears automatically on launch when previous crash stack exists',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '本地影院',
        password: 'RealPassword#1',
        startUnlocked: false,
      );
      fake.debugCrashText =
          '[Debug Crash] Uncaught/main (SDK 35)\njava.lang.IllegalStateException\n  at MainActivity.foo(MainActivity.kt:42)';

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('上次崩溃堆栈（Debug 已脱敏）'), findsOneWidget);
      expect(find.textContaining('IllegalStateException'), findsOneWidget);
      expect(find.text('复制堆栈'), findsOneWidget);

      await tester.tap(find.text('关闭'));
      await tester.pumpAndSettle();
      expect(find.text('上次崩溃堆栈（Debug 已脱敏）'), findsNothing);
    },
  );
}
