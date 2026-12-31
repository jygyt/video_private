import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/nas/nas_service.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart';
import 'phase3_nas_pip_test.dart';

class _UntrustedCertNasService extends FakeNasService {
  _UntrustedCertNasService(this.serverSha256);

  final String serverSha256;

  @override
  Future<List<NasEntry>> browse({
    required String sessionId,
    required String serverId,
    String subPath = '',
  }) async {
    browseCalls++;
    final server = servers.firstWhere((e) => e.id == serverId);
    if (server.trustedCertSha256 != serverSha256) {
      throw NasException('untrusted_cert', serverSha256);
    }
    return directories[subPath] ?? const [];
  }
}

void main() {
  testWidgets(
    'Biometric unlock: opt-in from settings, unlock via button, and auto-disable on key invalidation',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Master#2026',
        startUnlocked: true,
      )..biometricAvailable = true;

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Open Settings and enable biometric quick unlock.
      await tester.tap(find.byTooltip('安全与设置'));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('settings_biometric_switch')), findsOneWidget);
      await tester.tap(find.byKey(const Key('settings_biometric_switch')));
      await tester.pumpAndSettle();
      expect(fake.biometricEnabled, isTrue);

      // Lock vault -> generic biometric unlock button appears on AuthGatePage.
      await tester.drag(find.byType(SingleChildScrollView), const Offset(0, -800));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.text('立即锁定'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('立即锁定'));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('login_biometric_btn')), findsOneWidget);

      // Tap biometric unlock -> enters vault without typing password!
      await tester.tap(find.byKey(const Key('login_biometric_btn')));
      await tester.pumpAndSettle();
      expect(find.text('Video Private'), findsOneWidget);

      // Lock again and simulate Android Keystore invalidation (new fingerprint enrolled).
      await tester.tap(find.byTooltip('立即锁定'));
      await tester.pumpAndSettle();
      fake.biometricInvalidated = true;

      await tester.tap(find.byKey(const Key('login_biometric_btn')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('login_biometric_btn')), findsNothing);
      expect(find.textContaining('已自动停用快捷解锁'), findsOneWidget);
    },
  );

  testWidgets(
    'NAS self-signed HTTPS shows formatted SHA-256 fingerprint dialog, pins on confirm, and loads folder',
    (tester) async {
      const sha = 'a1b2c3d4e5f60718293a4b5c6d7e8f90';
      final fakeVault = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '影院',
        password: 'Pass#1',
        startUnlocked: true,
      );
      final fakeNas = _UntrustedCertNasService(sha)
        ..servers.add(
          const NasServer(
            id: 'nas-ssl',
            name: '家用群晖 HTTPS',
            protocol: 'webdav',
            baseUrl: 'https://192.168.1.88:5006/dav',
            username: 'nasuser',
            hasPassword: true,
          ),
        )
        ..directories[''] = const [
          NasEntry(
            path: '/dav/Test_4K.mkv',
            name: 'Test_4K.mkv',
            isDirectory: false,
            size: 1024 * 1024 * 500,
            ext: 'mkv',
            mime: 'video/x-matroska',
          ),
        ];

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fakeVault),
            nasServiceProvider.overrideWithValue(fakeNas),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.text('NAS'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('家用群晖 HTTPS'));
      await tester.pumpAndSettle();

      // Should surface formatted colon-grouped SHA-256 fingerprint dialog.
      expect(find.text('确认自签名证书指纹'), findsOneWidget);
      expect(
        find.textContaining('A1:B2:C3:D4:E5:F6:07:18:29:3A:4B:5C:6D:7E:8F:90'),
        findsOneWidget,
      );

      // Confirm trust -> saves pinned SHA-256 and automatically retries browse!
      await tester.tap(find.byKey(const Key('trust_cert_confirm_btn')));
      await tester.pumpAndSettle();

      expect(fakeNas.servers.single.trustedCertSha256, sha);
      expect(find.text('Test_4K.mkv'), findsOneWidget);
    },
  );
}
