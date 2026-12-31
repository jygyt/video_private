import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart';

void main() {
  testWidgets(
    'Vault management: storage summary, search, sort, rename, and batch delete',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass#1',
        startUnlocked: true,
      );
      fake.vaultItems.addAll([
        const VaultItem(
          id: 'v-1',
          name: 'Zebra_Trip.mp4',
          ext: 'mp4',
          mime: 'video/mp4',
          size: 500 * 1024 * 1024,
          durationMs: 60000,
          width: 1920,
          height: 1080,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 1000,
        ),
        const VaultItem(
          id: 'v-2',
          name: 'Alpha_HDR.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 1500 * 1024 * 1024,
          durationMs: 120000,
          width: 3840,
          height: 2160,
          subtitleCount: 1,
          hasThumbnail: false,
          createdAt: 2000,
        ),
        const VaultItem(
          id: 'v-3',
          name: 'Middle_Clip.mp4',
          ext: 'mp4',
          mime: 'video/mp4',
          size: 100 * 1024 * 1024,
          durationMs: 15000,
          width: 1280,
          height: 720,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 3000,
        ),
      ]);

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Switch to Private Vault tab.
      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();

      // 1. Storage summary displays count and total size (~2.05 GB).
      expect(find.byKey(const Key('vault_storage_summary')), findsOneWidget);
      expect(find.textContaining('共 3 项'), findsOneWidget);
      expect(find.textContaining('2.05 GB'), findsOneWidget);

      // 2. Sort by name puts Alpha_HDR.mkv above Middle_Clip.mp4 and Zebra_Trip.mp4.
      await tester.tap(find.byKey(const Key('vault_sort_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('按名称').last);
      await tester.pumpAndSettle();

      final alphaY = tester.getTopLeft(find.text('Alpha_HDR.mkv')).dy;
      final zebraY = tester.getTopLeft(find.text('Zebra_Trip.mp4')).dy;
      expect(alphaY, lessThan(zebraY));

      // 3. Search filters visible list.
      await tester.enterText(
        find.byKey(const Key('vault_search_field')),
        'HDR',
      );
      await tester.pumpAndSettle();
      expect(find.text('Alpha_HDR.mkv'), findsOneWidget);
      expect(find.text('Zebra_Trip.mp4'), findsNothing);

      // Clear search.
      await tester.tap(find.byTooltip('清空搜索'));
      await tester.pumpAndSettle();
      expect(find.text('Zebra_Trip.mp4'), findsOneWidget);

      // 4. Rename single item via popup menu.
      await tester.drag(find.byType(CustomScrollView), const Offset(0, -140));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('vault_item_more_v-1')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('重命名'));
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const Key('rename_vault_item_input')),
        'Renamed_Vacation',
      );
      await tester.tap(find.byKey(const Key('rename_vault_item_submit')));
      await tester.pumpAndSettle();
      expect(find.text('Renamed_Vacation.mp4'), findsOneWidget);

      // 5. Batch select two items and delete from vault.
      await tester.drag(find.byType(CustomScrollView), const Offset(0, 140));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('vault_batch_toggle_btn')));
      await tester.pumpAndSettle();
      await tester.drag(find.byType(CustomScrollView), const Offset(0, -200));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('vault_select_v-1')));
      await tester.tap(find.byKey(const Key('vault_select_v-3')));
      await tester.pumpAndSettle();

      await tester.drag(find.byType(CustomScrollView), const Offset(0, 200));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('vault_batch_delete_btn')));
      await tester.pumpAndSettle();
      await tester.tap(
        find.byKey(const Key('confirm_delete_vault_items_submit')),
      );
      await tester.pumpAndSettle();

      expect(fake.vaultItems.length, 1);
      expect(fake.vaultItems.single.id, 'v-2');
      expect(find.text('Alpha_HDR.mkv'), findsOneWidget);
      expect(find.text('Renamed_Vacation.mp4'), findsNothing);
    },
  );

  testWidgets(
    'Vault folders: create, move item, filter, rename folder, and delete folder preserving videos',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass#1',
        startUnlocked: true,
      );
      fake.vaultItems.addAll([
        const VaultItem(
          id: 'f-1',
          name: 'Movie_A.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 300 * 1024 * 1024,
          durationMs: 60000,
          width: 1920,
          height: 1080,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 2000,
        ),
        const VaultItem(
          id: 'f-2',
          name: 'Clip_B.mp4',
          ext: 'mp4',
          mime: 'video/mp4',
          size: 120 * 1024 * 1024,
          durationMs: 30000,
          width: 1280,
          height: 720,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 1000,
        ),
      ]);

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();

      // 1. Create a folder "电影".
      await tester.tap(find.byKey(const Key('vault_new_folder_btn')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('folder_name_input')), '电影');
      await tester.tap(find.byKey(const Key('folder_name_submit')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('vault_folder_chip_电影')), findsOneWidget);

      // 2. Switch back to 全部 and move Movie_A into "电影".
      await tester.tap(find.byKey(const Key('vault_folder_all')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('vault_item_more_f-1')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('移动到分组'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('move_target_电影')));
      await tester.pumpAndSettle();

      // 3. Filter by "电影" -> shows only Movie_A, hides Clip_B.
      await tester.tap(find.byKey(const Key('vault_folder_chip_电影')));
      await tester.pumpAndSettle();
      expect(find.text('Movie_A.mkv'), findsOneWidget);
      expect(find.text('Clip_B.mp4'), findsNothing);

      // 4. Rename folder "电影" -> "收藏".
      await tester.tap(find.byKey(const Key('vault_rename_folder_btn')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('folder_name_input')), '收藏');
      await tester.tap(find.byKey(const Key('folder_name_submit')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('vault_folder_chip_收藏')), findsOneWidget);
      expect(find.text('Movie_A.mkv'), findsOneWidget);

      // 5. Delete folder "收藏" -> videos stay intact in 未分组!
      await tester.tap(find.byKey(const Key('vault_delete_folder_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('confirm_delete_folder_submit')));
      await tester.pumpAndSettle();
      expect(fake.vaultItems.length, 2);
      expect(fake.vaultItems.every((e) => e.folder.isEmpty), isTrue);
      expect(find.text('Movie_A.mkv'), findsOneWidget);
      expect(find.text('Clip_B.mp4'), findsOneWidget);
    },
  );
}
