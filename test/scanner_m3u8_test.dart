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
  Future<List<ScannedMediaItem>> scanLocalVideos() async => items;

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
