import 'dart:typed_data';

import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart' show BackButton;
import 'package:video_private/features/auth/auth_controller.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:video_private/features/scanner/local_scanner_service.dart';
import 'package:video_private/features/vault/vault_controller.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;
import 'scanner_m3u8_test.dart' show FakeLocalScannerService;

class _FakePrivateEngine extends VideoEngine {
  _FakePrivateEngine(
    this.type,
    super.file,
    super.position,
    super.playing,
    super.speed,
  ) {
    duration = const Duration(minutes: 3);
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
    publish();
  }

  @override
  Future<void> release() async {
    released = true;
  }
}

void main() {
  Future<FakeVaultService> launchInterruptedImport(
    WidgetTester tester, {
    required bool hasResult,
    bool expired = false,
  }) async {
    final service =
        FakeVaultService(
            statusState: VaultStoreStatus.ready,
            password: 'RealMaster#2026',
          )
          ..pendingPicker = PickerRecovery(
            requestId: 'request-1',
            canResume: hasResult,
          )
          ..pickerGrantExpired = expired;
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          vaultServiceProvider.overrideWithValue(service),
          localScannerServiceProvider.overrideWithValue(
            FakeLocalScannerService(),
          ),
        ],
        child: const VideoPrivate(),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('picker_recovery')), findsNothing);
    await tester.enterText(
      find.byKey(const Key('login_password')),
      'RealMaster#2026',
    );
    await tester.tap(find.byKey(const Key('login_submit')));
    await tester.pumpAndSettle();
    expect(service.resumedImports, 0);
    expect(find.byKey(const Key('picker_recovery')), findsOneWidget);
    return service;
  }

  testWidgets(
    'restored picker waits for unlock and explicit copy confirmation',
    (tester) async {
      final service = await launchInterruptedImport(tester, hasResult: true);
      service.nextImportedItem = VaultItem.fromMap({
        'id': 'resumed',
        'name': 'clip.mov',
      });
      await tester.tap(find.text('继续导入'));
      await tester.pumpAndSettle();
      expect(service.resumedImports, 1);
      expect(service.importCalls, 0);
      expect(service.deleteOriginalCalls, 0);
      expect(find.text('clip.mov'), findsOneWidget);
      expect(find.byKey(const Key('picker_recovery')), findsNothing);
    },
  );

  testWidgets(
    'missing picker result offers re-selection and can be dismissed',
    (tester) async {
      final service = await launchInterruptedImport(tester, hasResult: false);
      expect(find.text('继续导入'), findsNothing);
      expect(find.text('重新选择'), findsOneWidget);
      await tester.tap(find.text('忽略'));
      await tester.pumpAndSettle();
      expect(service.pendingPicker, isNull);
      expect(service.resumedImports, 0);
      expect(find.byKey(const Key('picker_recovery')), findsNothing);
    },
  );

  testWidgets(
    'expired picker grant keeps the vault unlocked and offers a retry',
    (tester) async {
      final service = await launchInterruptedImport(
        tester,
        hasResult: true,
        expired: true,
      );
      await tester.tap(find.text('继续导入'));
      await tester.pumpAndSettle();
      expect(service.lockCalls, 0);
      expect(find.textContaining('请重新选择'), findsOneWidget);
      expect(find.byKey(const Key('picker_recovery')), findsNothing);
      expect(find.byKey(const Key('vault_import_copy')), findsOneWidget);
      expect(find.textContaining('已加密复制到私密库'), findsNothing);
    },
  );

  testWidgets(
    'retry after missing result opens folders without another external picker',
    (tester) async {
      final service = await launchInterruptedImport(tester, hasResult: false);
      await tester.tap(find.text('重新选择'));
      await tester.pumpAndSettle();
      expect(find.text('内部存储'), findsOneWidget);
      expect(find.byKey(const Key('scanner_delete_toggle')), findsNothing);
      expect(service.pendingPicker, isNull);
      expect(service.importCalls, 0);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('picker_recovery')), findsNothing);
    },
  );

  testWidgets(
    'Phase 1C: copy-only import, private playback grant + revoke on exit, decrypted export, and wipe on lock',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'StrongPass#1C',
        startUnlocked: true,
      );
      fake.nextImportedItem = const VaultItem(
        id: 'item-1',
        name: 'hdr_demo.mkv',
        ext: 'mkv',
        mime: 'video/x-matroska',
        size: 1024 * 1024 * 50,
        durationMs: 90000,
        width: 3840,
        height: 2160,
        subtitleCount: 1,
        hasThumbnail: true,
        createdAt: 1798614000000,
      );
      fake.thumbnails['item-1'] = Uint8List.fromList([1, 2, 3, 4]);

      final engines = <_FakePrivateEngine>[];

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fake),
            engineFactory.overrideWithValue((type, file, pos, play, speed) {
              final e = _FakePrivateEngine(type, file, pos, play, speed);
              engines.add(e);
              return e;
            }),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Switch to Private Vault tab.
      await tester.tap(find.text('私密库'));
      await tester.pumpAndSettle();

      expect(find.textContaining('仅复制'), findsWidgets);
      expect(find.text('删除原片'), findsNothing);

      // Import copy-only video.
      await tester.tap(find.byKey(const Key('vault_import_copy')));
      await tester.pumpAndSettle();

      expect(find.text('hdr_demo.mkv'), findsOneWidget);
      expect(fake.importCalls, 1);

      // Tap private item -> opens PlayerPage with Media3 direct vpriv:// URI + MPV proxy token.
      await tester.tap(find.text('hdr_demo.mkv'));
      await tester.pumpAndSettle();

      expect(engines, hasLength(1));
      expect(engines.single.type, Engine.media3);
      expect(engines.single.file.isPrivate, isTrue);
      expect(engines.single.file.uri, startsWith('vpriv://'));
      expect(engines.single.file.mpvUrl, startsWith('http://127.0.0.1:'));
      expect(engines.single.file.mpvToken, isNotEmpty);

      // Fallback to MPV preserves private proxy URL & token.
      engines.single.fail('unsupported');
      await tester.pumpAndSettle();
      expect(engines, hasLength(2));
      expect(engines.last.type, Engine.mpv);
      expect(engines.last.file.mpvUrl, engines.first.file.mpvUrl);
      expect(engines.last.file.mpvToken, engines.first.file.mpvToken);

      // Exit player -> revokes stream grant cleanly.
      await tester.tap(find.byType(BackButton));
      await tester.pumpAndSettle();
      expect(engines.last.released, isTrue);
      expect(fake.revokedStreams, contains(engines.first.file.streamId));

      // Export decrypted with explicit plaintext exposure confirmation.
      await tester.tap(find.byTooltip('解密导出'));
      await tester.pumpAndSettle();
      expect(find.textContaining('以明文形式导出'), findsOneWidget);
      await tester.tap(find.byKey(const Key('confirm_export_submit')));
      await tester.pumpAndSettle();
      expect(fake.exportCalls, 1);
      expect(find.textContaining('校验一致'), findsOneWidget);
      // Vault item remains intact after export.
      expect(find.text('hdr_demo.mkv'), findsOneWidget);

      // Locking clears in-memory vault state immediately.
      final container = ProviderScope.containerOf(
        tester.element(find.byType(VideoPrivate)),
      );
      await container.read(authProvider.notifier).lockNow();
      await tester.pumpAndSettle();
      expect(container.read(vaultProvider).items, isEmpty);
      expect(container.read(vaultProvider).thumbnails, isEmpty);
      expect(find.byKey(const Key('login_password')), findsOneWidget);
    },
  );
}
