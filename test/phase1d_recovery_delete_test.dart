import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/main.dart';

import 'auth_phase1b_test.dart' show FakeVaultService;

void main() {
  testWidgets(
    'Phase 1D: verified original delete requires explicit confirmation, handles mismatch/cancel, and updates status',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass1D#UI',
        autoLockSeconds: 0,
        startUnlocked: true,
      );
      fake.vaultItems.add(
        const VaultItem(
          id: 'v-1',
          name: 'vacation_4k.mkv',
          ext: 'mkv',
          mime: 'video/x-matroska',
          size: 1024 * 1024 * 80,
          durationMs: 60000,
          width: 3840,
          height: 2160,
          subtitleCount: 0,
          hasThumbnail: false,
          createdAt: 1798614000000,
          canDeleteOriginal: true,
          sourceDeleteState: 'KEPT',
          sourceIndexState: 'NOT_APPLICABLE',
        ),
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.textContaining('私密库'));
      await tester.pumpAndSettle();

      expect(find.text('vacation_4k.mkv'), findsOneWidget);
      expect(find.textContaining('原片已保留'), findsOneWidget);
      expect(find.byTooltip('安全删除原片'), findsOneWidget);

      // 1. Source mismatch keeps original and reports honest reason.
      fake.nextDeleteOutcome = const VaultDeleteOutcome(
        itemId: 'v-1',
        requestId: null,
        deleteStatus: 'KEPT',
        indexStatus: 'NOT_APPLICABLE',
        reason: 'source_mismatch',
      );
      await tester.tap(find.byTooltip('安全删除原片'));
      await tester.pumpAndSettle();
      expect(find.textContaining('不进系统相册回收站'), findsOneWidget);
      await tester.tap(find.byKey(const Key('confirm_delete_original_submit')));
      await tester.pumpAndSettle();
      expect(fake.deleteOriginalCalls, 1);
      expect(find.textContaining('原文件已变化'), findsOneWidget);
      expect(find.byTooltip('安全删除原片'), findsOneWidget);

      // 2. Verified delete succeeds, updates badge, hides delete button.
      fake.nextDeleteOutcome = const VaultDeleteOutcome(
        itemId: 'v-1',
        requestId: 'req-1',
        deleteStatus: 'DELETED',
        indexStatus: 'SYNCED',
        reason: 'deleted_verified',
      );
      await tester.tap(find.byTooltip('安全删除原片'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('confirm_delete_original_submit')));
      await tester.pumpAndSettle();
      expect(fake.deleteOriginalCalls, 2);
      expect(find.textContaining('原片已删除'), findsWidgets);
      expect(find.byTooltip('安全删除原片'), findsNothing);
    },
  );

  testWidgets(
    'Phase 1D: settings health check displays recovery counts and reconciles pending delete requests',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '私密空间',
        password: 'Pass1D#UI',
        startUnlocked: true,
      );
      fake.nextHealthReport = const VaultHealthReport(
        healthyCount: 2,
        rebuiltCount: 1,
        missingCount: 0,
        corruptedCount: 1,
        tempCleanedCount: 1,
        pendingDeleteCount: 1,
      );
      fake.nextReconcileOutcomes = const [
        VaultDeleteOutcome(
          itemId: 'v-2',
          requestId: 'req-pending',
          deleteStatus: 'DELETED',
          indexStatus: 'SYNCED',
          reason: 'reconciled_deleted',
        ),
      ];

      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.byTooltip('安全与设置'));
      await tester.pumpAndSettle();

      await tester.tap(find.text('空间健康检查与索引重建'));
      await tester.pumpAndSettle();

      expect(fake.healthCheckCalls, 1);
      expect(find.textContaining('健康条目：2'), findsOneWidget);
      expect(find.textContaining('已重建索引：1'), findsOneWidget);
      expect(find.textContaining('损坏文件（已保留）：1'), findsOneWidget);
      expect(find.textContaining('待核对删除：1'), findsOneWidget);

      await tester.tap(find.byKey(const Key('reconcile_pending_deletes_btn')));
      await tester.pumpAndSettle();
      expect(fake.reconcileCalls, 1);
      expect(find.textContaining('已核对 1 项未决删除'), findsOneWidget);
    },
  );
}
