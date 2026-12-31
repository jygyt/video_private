import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/scanner/local_scanner_service.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;

class FakeLocalScannerService implements LocalScannerService {
  FakeLocalScannerService({this.hasAccess = true, this.items = const []});

  bool hasAccess;
  List<ScannedMediaItem> items;
  int requestAccessCalls = 0;
  int importBatchCalls = 0;
  bool? lastDeleteAfterVerify;
  List<ScannedMediaItem> lastImportedSelection = const [];

  @override
  Future<bool> hasAllFilesAccess() async => hasAccess;

  @override
  Future<bool> requestAllFilesAccess() async {
    requestAccessCalls++;
    hasAccess = true;
    return true;
  }

  @override
  Future<LocalScanResult> scanLocalVideos({
    required int requestId,
    String? folder,
  }) async => LocalScanResult(items: items);

  @override
  Future<void> cancelScan(int requestId) async {}

  @override
  Future<BatchImportSummary> importScannedItems({
    required String sessionId,
    required List<ScannedMediaItem> items,
    required bool deleteAfterVerify,
  }) async {
    importBatchCalls++;
    lastImportedSelection = List.of(items);
    lastDeleteAfterVerify = deleteAfterVerify;
    return BatchImportSummary(
      imported: items.length,
      failed: 0,
      deleted: deleteAfterVerify ? items.length : 0,
      kept: deleteAfterVerify ? 0 : items.length,
    );
  }
}

void main() {
  const channel = MethodChannel('vp/scanner');
  Future<FakeVaultService> openVault(
    WidgetTester tester,
    Future<Object?> Function(MethodCall) handler,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, handler);
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    final vault = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      startUnlocked: true,
    );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [vaultServiceProvider.overrideWithValue(vault)],
        child: const VideoPrivate(),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('私密库'));
    await tester.pumpAndSettle();
    return vault;
  }

  testWidgets('leaving a running scan cancels that native request', (
    tester,
  ) async {
    final pending = Completer<Object?>();
    int? started;
    int? cancelled;
    await openVault(tester, (call) async {
      if (call.method == 'permissionStatus') return {'hasAllFilesAccess': true};
      if (call.method == 'scanLocalVideos') {
        started = (call.arguments as Map?)?['requestId'] as int?;
        return pending.future;
      }
      if (call.method == 'cancelScan') {
        cancelled = (call.arguments as Map)['requestId'] as int;
      }
      return null;
    });
    await tester.tap(find.byKey(const Key('open_local_scanner_btn')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    pending.complete({'items': [], 'folders': []});
    await tester.pump();
    expect(started, isNotNull);
    expect(cancelled, started);
    expect(find.text('私密库'), findsOneWidget);
  });

  testWidgets(
    'switching from a slow scan loads the root and ignores a late result',
    (tester) async {
      final pending = Completer<Object?>();
      int? recursiveId;
      int? cancelledId;
      await openVault(tester, (call) async {
        if (call.method == 'permissionStatus') {
          return {'hasAllFilesAccess': true};
        }
        final args = call.arguments as Map;
        if (call.method == 'cancelScan') {
          cancelledId = args['requestId'] as int;
          return null;
        }
        if (args['folder'] == null) {
          recursiveId = args['requestId'] as int;
          return pending.future;
        }
        return {
          'folders': ['Movies'],
          'items': [],
        };
      });
      await tester.tap(find.byKey(const Key('open_local_scanner_btn')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
      await tester.tap(find.text('停止扫描，按文件夹选择'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
      pending.complete({
        'items': [
          {'name': 'stale.mp4'},
        ],
      });
      await tester.pumpAndSettle();
      expect(recursiveId, isNotNull);
      expect(cancelledId, recursiveId);
      expect(find.text('Movies'), findsOneWidget);
      expect(find.text('stale.mp4'), findsNothing);
    },
  );

  testWidgets('folder import stays in app and copies only the selected file', (
    tester,
  ) async {
    final folders = <String?>[];
    Map? batch;
    final vault = await openVault(tester, (call) async {
      if (call.method == 'permissionStatus') return {'hasAllFilesAccess': true};
      if (call.method == 'scanLocalVideos') {
        final path = (call.arguments as Map)['folder'] as String?;
        folders.add(path);
        if (path == '') {
          return {
            'folders': ['Download'],
            'items': [],
          };
        }
        return {
          'folders': [],
          'items': [
            {'path': '/storage/emulated/0/Download/a.mp4', 'name': 'a.mp4'},
            {'path': '/storage/emulated/0/Download/b.mp4', 'name': 'b.mp4'},
          ],
        };
      }
      if (call.method == 'importScannedItems') {
        batch = call.arguments as Map;
        return {'imported': 1, 'kept': 1};
      }
      throw StateError(call.method);
    });
    await tester.tap(find.text('按文件夹选择视频'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Download'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('a.mp4'));
    await tester.pump();
    await tester.tap(find.byKey(const Key('scanner_import_submit')));
    await tester.pumpAndSettle();
    expect(folders, ['', 'Download']);
    expect(vault.importCalls, 0);
    expect(batch!['deleteAfterVerify'], false);
    expect(
      (batch!['items'] as List).single['path'],
      '/storage/emulated/0/Download/a.mp4',
    );
    expect(find.textContaining('已入库 1 项'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(folders.last, '');
    expect(find.text('a.mp4'), findsNothing);
  });

  testWidgets(
    'Scanner filters browser downloads & M3U8 bundles and batch imports with optional verified delete',
    (tester) async {
      final vaultFake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass#Scan',
        startUnlocked: true,
      );
      final scannerFake = FakeLocalScannerService(
        hasAccess: true,
        items: const [
          ScannedMediaItem(
            path: '/storage/emulated/0/Quark/Download/Movie4K/index.m3u8',
            name: 'Movie4K',
            folder: 'Quark/Download/Movie4K',
            ext: 'm3u8',
            mime: 'video/mp2t',
            kind: 'm3u8_bundle',
            size: 1024 * 1024 * 320,
            durationMs: 3600000,
            segmentCount: 180,
            isBrowserDownload: true,
            lastModifiedMs: 1798614000000,
          ),
          ScannedMediaItem(
            path: '/storage/emulated/0/DCIM/Camera/trip.mp4',
            name: 'trip.mp4',
            folder: 'DCIM/Camera',
            ext: 'mp4',
            mime: 'video/mp4',
            kind: 'single_file',
            size: 1024 * 1024 * 45,
            durationMs: 60000,
            segmentCount: 1,
            isBrowserDownload: false,
            lastModifiedMs: 1798613000000,
          ),
        ],
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(vaultFake),
            localScannerServiceProvider.overrideWithValue(scannerFake),
          ],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Switch to Private Vault and open Built-in Local/M3U8 Scanner.
      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('open_local_scanner_btn')));
      await tester.pumpAndSettle();

      // Both items appear; M3U8 shows aggregated segment count.
      expect(find.text('Movie4K'), findsOneWidget);
      expect(find.textContaining('180 分片'), findsOneWidget);
      expect(find.text('trip.mp4'), findsOneWidget);

      // Filter by M3U8 hides regular mp4.
      await tester.tap(find.text('M3U8 缓存'));
      await tester.pumpAndSettle();
      expect(find.text('Movie4K'), findsOneWidget);
      expect(find.text('trip.mp4'), findsNothing);

      // Select Movie4K, enable verified delete, confirm dialog, and import.
      await tester.tap(find.text('Movie4K'));
      await tester.pump();
      await tester.tap(find.byKey(const Key('scanner_delete_toggle')));
      await tester.pump();
      await tester.tap(find.byKey(const Key('scanner_import_submit')));
      await tester.pumpAndSettle();

      // Must show confirmation dialog before deleting originals.
      expect(find.textContaining('永久删除'), findsWidgets);
      await tester.tap(find.byKey(const Key('scanner_confirm_delete_import')));
      await tester.pumpAndSettle();

      expect(scannerFake.importBatchCalls, 1);
      expect(scannerFake.lastDeleteAfterVerify, isTrue);
      expect(scannerFake.lastImportedSelection.single.name, 'Movie4K');
      expect(find.textContaining('已入库 1 项'), findsOneWidget);
    },
  );
}
