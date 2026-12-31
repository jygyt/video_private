import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/update/app_updater.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart';

class _FakeAppUpdateService implements AppUpdateService {
  _FakeAppUpdateService({this.nextResult});

  AppUpdateCheckResult? nextResult;
  void Function(int percent)? _listener;
  int checkCalls = 0;
  int downloadCalls = 0;

  @override
  void setProgressListener(void Function(int percent)? listener) {
    _listener = listener;
  }

  @override
  Future<AppVersionInfo> getVersionInfo() async => const AppVersionInfo(
    versionName: '0.1.0',
    versionCode: 1,
    serverUrl: 'http://222.30.195.143:8080',
  );

  @override
  Future<AppUpdateCheckResult> checkUpdate() async {
    checkCalls++;
    return nextResult ??
        const AppUpdateCheckResult(
          currentVersion: '0.1.0',
          currentVersionCode: 1,
          hasUpdate: false,
        );
  }

  @override
  Future<void> downloadAndInstall(AppRelease release) async {
    downloadCalls++;
    _listener?.call(50);
    _listener?.call(100);
  }
}

void main() {
  testWidgets(
    'App updater: auto-check banner shows new version from jygyt_web and triggers verified download',
    (tester) async {
      final fakeVault = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass#1',
        startUnlocked: true,
      );
      final fakeUpdater = _FakeAppUpdateService(
        nextResult: const AppUpdateCheckResult(
          currentVersion: '0.1.0',
          currentVersionCode: 1,
          hasUpdate: true,
          release: AppRelease(
            id: 42,
            version: '0.2.0',
            versionCode: 2,
            arch: 'arm64',
            fileName: 'video-private-0.2.0-arm64.apk',
            fileSize: 21 * 1024 * 1024,
            sha256: '0123456789abcdef',
            changelog: '极速本地扫描与私密库分组',
            forceUpdate: false,
            downloadUrl: 'http://222.30.195.143:8080/api/public/downloads/42',
          ),
        ),
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fakeVault),
            appUpdateServiceProvider.overrideWithValue(fakeUpdater),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Auto-check banner appears on LibraryPage.
      expect(find.byKey(const Key('app_update_banner')), findsOneWidget);
      expect(find.textContaining('发现新版本 v0.2.0'), findsOneWidget);

      // Tap 更新 -> shows changelog & SHA-256 -> tap 立即下载更新.
      await tester.tap(find.byKey(const Key('app_update_banner_btn')));
      await tester.pumpAndSettle();
      expect(find.textContaining('极速本地扫描与私密库分组'), findsOneWidget);
      expect(find.textContaining('SHA-256'), findsOneWidget);

      await tester.tap(find.byKey(const Key('update_download_submit')));
      await tester.pumpAndSettle();
      expect(fakeUpdater.downloadCalls, 1);
      expect(find.textContaining('正在调起系统安装界面'), findsOneWidget);
    },
  );
}
