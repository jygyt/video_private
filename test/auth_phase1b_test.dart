import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:video_private/features/auth/auth_controller.dart';
import 'package:video_private/features/auth/vault_service.dart';
import 'package:video_private/features/library/library.dart';
import 'package:video_private/features/player/engine.dart';
import 'package:video_private/features/player/player_page.dart';
import 'package:video_private/main.dart';

class FakeVaultService implements VaultService {
  FakeVaultService({
    this.statusState = VaultStoreStatus.uninitialized,
    this.displayName = '',
    this.password,
    this.autoLockSeconds = 0,
    bool startUnlocked = false,
  }) : _sessionId = startUnlocked ? 'session-1' : null;

  VaultStoreStatus statusState;
  String displayName;
  String? password;
  String? decoyPassword;
  int autoLockSeconds;
  String? _sessionId;
  String? _activeRole;
  int _sessionCounter = 1;
  int lockCalls = 0;
  int importCalls = 0;
  PickerRecovery? pendingPicker;
  int resumedImports = 0;
  bool pickerGrantExpired = false;
  int exportCalls = 0;
  int healthCheckCalls = 0;
  int deleteOriginalCalls = 0;
  int reconcileCalls = 0;
  int pendingShares = 0;
  int importSharesCalls = 0;
  bool biometricAvailable = false;
  bool biometricEnabled = false;
  bool biometricInvalidated = false;
  String? debugCrashText;
  VaultItem? nextImportedItem;
  VaultHealthReport nextHealthReport = const VaultHealthReport(
    healthyCount: 0,
    rebuiltCount: 0,
    missingCount: 0,
    corruptedCount: 0,
    tempCleanedCount: 0,
    pendingDeleteCount: 0,
  );
  VaultDeleteOutcome? nextDeleteOutcome;
  List<VaultDeleteOutcome> nextReconcileOutcomes = const [];
  final List<VaultItem> vaultItems = [];
  final Set<String> vaultFolders = <String>{};
  final Map<String, Uint8List> thumbnails = {};
  final List<String> revokedStreams = [];
  void Function()? _onScreenLocked;
  void Function(String sessionId, bool visible)? onDeleteConfirmation;

  @override
  void setOnDeleteConfirmation(
    void Function(String sessionId, bool visible)? handler,
  ) {
    onDeleteConfirmation = handler;
  }

  void Function(int count)? _onPendingShares;

  @override
  void setOnNativeScreenLocked(void Function()? handler) {
    _onScreenLocked = handler;
  }

  @override
  void setOnPendingShares(void Function(int count)? handler) {
    _onPendingShares = handler;
  }

  void triggerPendingShares(int count) {
    pendingShares = count;
    _onPendingShares?.call(count);
  }

  void triggerNativeScreenLock() {
    _sessionId = null;
    lockCalls++;
    _onScreenLocked?.call();
  }

  VaultSnapshot _snapshot() => VaultSnapshot(
    storeStatus: statusState,
    displayName: displayName,
    autoLockSeconds: autoLockSeconds,
    locked: _sessionId == null,
    sessionId: _sessionId,
    role: _sessionId == null ? null : (_activeRole ?? 'real'),
  );

  @override
  Future<VaultSnapshot> status() async => _snapshot();

  @override
  Future<VaultSnapshot> setup({
    required String displayName,
    required String password,
  }) async {
    if (statusState != VaultStoreStatus.uninitialized) {
      throw const VaultException('invalid_state');
    }
    this.displayName = displayName.trim().isEmpty ? '本地空间' : displayName.trim();
    this.password = password;
    statusState = VaultStoreStatus.ready;
    _sessionId = 'session-${++_sessionCounter}';
    return _snapshot();
  }

  @override
  Future<VaultUnlockResponse> unlock(String password) async {
    if (statusState == VaultStoreStatus.uninitialized) {
      return VaultUnlockResponse(VaultUnlockResult.uninitialized, _snapshot());
    }
    if (statusState == VaultStoreStatus.corrupted) {
      return VaultUnlockResponse(VaultUnlockResult.corrupted, _snapshot());
    }
    if (password == this.password) {
      _activeRole = 'real';
      _sessionId = 'session-${++_sessionCounter}';
      return VaultUnlockResponse(VaultUnlockResult.success, _snapshot());
    }
    if (decoyPassword != null && password == decoyPassword) {
      _activeRole = 'decoy';
      _sessionId = 'session-${++_sessionCounter}';
      return VaultUnlockResponse(VaultUnlockResult.success, _snapshot());
    }
    _sessionId = null;
    _activeRole = null;
    return VaultUnlockResponse(VaultUnlockResult.invalid, _snapshot());
  }

  @override
  Future<VaultSnapshot> changePassword({
    required String sessionId,
    required String currentPassword,
    required String newPassword,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    if (currentPassword != password) {
      throw const VaultException('invalid_password');
    }
    password = newPassword;
    return _snapshot();
  }

  @override
  Future<VaultSnapshot> setAutoLockSeconds({
    required String sessionId,
    required int seconds,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    if (!const {0, 30, 60, 300}.contains(seconds)) {
      throw const VaultException('invalid_argument');
    }
    autoLockSeconds = seconds;
    return _snapshot();
  }

  @override
  Future<VaultSnapshot> lock() async {
    lockCalls++;
    _sessionId = null;
    return _snapshot();
  }

  @override
  Future<bool> verifySession(String sessionId) async =>
      _sessionId != null && _sessionId == sessionId;

  @override
  Future<BiometricStatus> biometricStatus() async => BiometricStatus(
    available: biometricAvailable,
    enabled: biometricAvailable && biometricEnabled,
  );

  @override
  Future<bool> enableBiometric(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    if (!biometricAvailable) throw const VaultException('biometric_error');
    biometricEnabled = true;
    biometricInvalidated = false;
    return true;
  }

  @override
  Future<bool> disableBiometric(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    biometricEnabled = false;
    return true;
  }

  @override
  Future<VaultSnapshot> unlockWithBiometric() async {
    if (!biometricEnabled) throw const VaultException('biometric_disabled');
    if (biometricInvalidated) {
      biometricEnabled = false;
      throw const VaultException('biometric_invalidated');
    }
    _activeRole = 'real';
    _sessionId = 'session-${++_sessionCounter}';
    return _snapshot();
  }

  @override
  Future<List<VaultItem>> listItems(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    return List.of(vaultItems);
  }

  @override
  Future<Uint8List?> readThumbnail({
    required String sessionId,
    required String itemId,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    return thumbnails[itemId];
  }

  @override
  Future<PickerRecovery?> pickerRecovery(String sessionId) async {
    if (_sessionId != sessionId) throw const VaultException('locked');
    return pendingPicker;
  }

  @override
  Future<bool> resolvePickerRecovery({
    required String sessionId,
    required String requestId,
    required bool resume,
  }) async {
    if (_sessionId != sessionId) throw const VaultException('locked');
    if (pendingPicker?.requestId != requestId) {
      throw const VaultException('invalid_state');
    }
    pendingPicker = null;
    if (!resume) return false;
    if (pickerGrantExpired) throw const VaultException('unreadable');
    resumedImports++;
    if (nextImportedItem != null) vaultItems.add(nextImportedItem!);
    return true;
  }

  @override
  Future<VaultItem?> importPickCopyOnly({
    required String sessionId,
    bool all = false,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    importCalls++;
    final item = nextImportedItem;
    if (item != null && !vaultItems.any((e) => e.id == item.id)) {
      vaultItems.insert(0, item);
    }
    return item;
  }

  @override
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String itemId,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final item = vaultItems.firstWhere((e) => e.id == itemId);
    final streamId = 'stream-${item.id}';
    return VaultPlaybackGrant(
      itemId: item.id,
      streamId: streamId,
      media3Uri: 'vpriv://$sessionId/${item.id}',
      media3Subtitles: const [],
      mpvUrl: 'http://127.0.0.1:45678/stream/$streamId',
      mpvToken: 'a' * 64,
      mpvSubtitles: const [],
      name: item.name,
      ext: item.ext,
      mime: item.mime,
      size: item.size,
      durationMs: item.durationMs,
    );
  }

  @override
  Future<void> closePlaybackGrant(String streamId) async {
    revokedStreams.add(streamId);
  }

  @override
  Future<VaultExportResult?> exportPickDecrypted({
    required String sessionId,
    required String itemId,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    exportCalls++;
    final item = vaultItems.firstWhere((e) => e.id == itemId);
    return VaultExportResult(exportedSize: item.size, readbackVerified: true);
  }

  @override
  Future<VaultHealthReport> runHealthCheckAndRebuild(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    healthCheckCalls++;
    return nextHealthReport;
  }

  @override
  Future<VaultDeleteOutcome> deleteOriginalVerified({
    required String sessionId,
    required String itemId,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    deleteOriginalCalls++;
    final outcome =
        nextDeleteOutcome ??
        VaultDeleteOutcome(
          itemId: itemId,
          requestId: 'req-$itemId',
          deleteStatus: 'DELETED',
          indexStatus: 'SYNCED',
          reason: 'deleted_verified',
        );
    final idx = vaultItems.indexWhere((e) => e.id == itemId);
    if (idx >= 0) {
      vaultItems[idx] = vaultItems[idx].copyWith(
        sourceDeleteState: outcome.deleteStatus,
        sourceIndexState: outcome.indexStatus,
        canDeleteOriginal: outcome.deleteStatus == 'KEPT',
      );
    }
    return outcome;
  }

  @override
  Future<List<VaultDeleteOutcome>> reconcilePendingDeleteRequests(
    String sessionId,
  ) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    reconcileCalls++;
    return nextReconcileOutcomes;
  }

  @override
  Future<VaultItem> renameVaultItem({
    required String sessionId,
    required String itemId,
    required String newName,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final cleaned = newName.trim();
    if (cleaned.isEmpty) throw const VaultException('invalid_argument');
    final idx = vaultItems.indexWhere((e) => e.id == itemId);
    if (idx < 0) throw const VaultException('not_found');
    final cur = vaultItems[idx];
    final nextName = cleaned.contains('.') || cur.ext.isEmpty
        ? cleaned
        : '$cleaned.${cur.ext}';
    final updated = cur.copyWith(name: nextName);
    vaultItems[idx] = updated;
    return updated;
  }

  @override
  Future<int> deleteVaultItems({
    required String sessionId,
    required List<String> itemIds,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final set = itemIds.toSet();
    final before = vaultItems.length;
    vaultItems.removeWhere((e) => set.contains(e.id));
    for (final id in set) {
      thumbnails.remove(id);
    }
    return before - vaultItems.length;
  }

  @override
  Future<List<String>> listVaultFolders(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final all = <String>{
      ...vaultFolders,
      for (final item in vaultItems)
        if (item.folder.isNotEmpty) item.folder,
    }.toList()..sort((a, b) => a.toLowerCase().compareTo(b.toLowerCase()));
    return all;
  }

  @override
  Future<List<String>> createVaultFolder({
    required String sessionId,
    required String name,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final clean = name.trim();
    if (clean.isEmpty) throw const VaultException('invalid_argument');
    vaultFolders.add(clean);
    return listVaultFolders(sessionId);
  }

  @override
  Future<List<String>> renameVaultFolder({
    required String sessionId,
    required String oldName,
    required String newName,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final cleanNew = newName.trim();
    if (cleanNew.isEmpty) throw const VaultException('invalid_argument');
    vaultFolders.remove(oldName);
    vaultFolders.add(cleanNew);
    for (var i = 0; i < vaultItems.length; i++) {
      if (vaultItems[i].folder == oldName) {
        vaultItems[i] = vaultItems[i].copyWith(folder: cleanNew);
      }
    }
    return listVaultFolders(sessionId);
  }

  @override
  Future<List<String>> deleteVaultFolder({
    required String sessionId,
    required String name,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    vaultFolders.remove(name);
    for (var i = 0; i < vaultItems.length; i++) {
      if (vaultItems[i].folder == name) {
        vaultItems[i] = vaultItems[i].copyWith(folder: '');
      }
    }
    return listVaultFolders(sessionId);
  }

  @override
  Future<int> moveVaultItemsToFolder({
    required String sessionId,
    required List<String> itemIds,
    required String folderName,
  }) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    final clean = folderName.trim();
    if (clean.isNotEmpty) vaultFolders.add(clean);
    final ids = itemIds.toSet();
    var moved = 0;
    for (var i = 0; i < vaultItems.length; i++) {
      if (ids.contains(vaultItems[i].id)) {
        vaultItems[i] = vaultItems[i].copyWith(folder: clean);
        moved++;
      }
    }
    return moved;
  }

  @override
  Future<VaultSnapshot> configureDecoyPassword({
    required String sessionId,
    required String realPassword,
    required String decoyPassword,
  }) async {
    if (_sessionId == null ||
        _sessionId != sessionId ||
        (_activeRole ?? 'real') != 'real') {
      throw const VaultException('locked');
    }
    if (realPassword != password) {
      throw const VaultException('invalid_password');
    }
    if (decoyPassword.isEmpty || decoyPassword == realPassword) {
      throw const VaultException('invalid_argument');
    }
    this.decoyPassword = decoyPassword;
    return _snapshot();
  }

  @override
  Future<VaultSnapshot> disableDecoySpace({
    required String sessionId,
    required String realPassword,
  }) async {
    if (_sessionId == null ||
        _sessionId != sessionId ||
        (_activeRole ?? 'real') != 'real') {
      throw const VaultException('locked');
    }
    if (realPassword != password) {
      throw const VaultException('invalid_password');
    }
    decoyPassword = null;
    return _snapshot();
  }

  @override
  Future<int> pendingShareCount() async => pendingShares;

  @override
  Future<void> dismissPendingShares() async {
    pendingShares = 0;
  }

  @override
  Future<ShareImportSummary> importPendingShares(String sessionId) async {
    if (_sessionId == null || _sessionId != sessionId) {
      throw const VaultException('locked');
    }
    importSharesCalls++;
    final count = pendingShares;
    pendingShares = 0;
    return ShareImportSummary(imported: count, skipped: 0, failed: 0);
  }

  @override
  Future<String?> readDebugCrash({bool manual = false}) async {
    final text = debugCrashText;
    if (!manual) debugCrashText = null;
    return text;
  }

  @override
  Future<void> debugBreadcrumb(String tag) async {}
}

void main() {
  testWidgets(
    'A01: first launch requires setup with anti-loss acknowledgment before library access',
    (tester) async {
      final fake = FakeVaultService();
      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Must land on setup screen, never exposing library actions.
      expect(find.text('创建本地私密空间'), findsOneWidget);
      expect(find.text('选择视频'), findsNothing);
      expect(find.textContaining('卸载'), findsOneWidget);

      await tester.enterText(find.byKey(const Key('setup_name')), '个人影院');
      await tester.enterText(
        find.byKey(const Key('setup_password')),
        'StrongPass#2026',
      );
      await tester.enterText(
        find.byKey(const Key('setup_confirm')),
        'StrongPass#2026',
      );
      await tester.ensureVisible(find.byKey(const Key('setup_risk_checkbox')));
      await tester.tap(find.byKey(const Key('setup_risk_checkbox')));
      await tester.pump();
      await tester.ensureVisible(find.byKey(const Key('setup_submit')));
      await tester.tap(find.byKey(const Key('setup_submit')));
      await tester.pumpAndSettle();

      expect(find.text('播放本地视频'), findsOneWidget);
      expect(fake.displayName, '个人影院');
    },
  );

  testWidgets(
    'A01: cold start with ready vault enforces login gate and rejects wrong password',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '个人影院',
        password: 'StrongPass#2026',
        startUnlocked: false,
      );
      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('个人影院'), findsOneWidget);
      expect(find.text('选择视频'), findsNothing);

      // Wrong password stays locked with generic failure message.
      await tester.enterText(find.byKey(const Key('login_password')), 'wrong');
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();
      expect(find.textContaining('密码不正确'), findsOneWidget);
      expect(find.text('选择视频'), findsNothing);

      // Correct password unlocks to library.
      await tester.enterText(
        find.byKey(const Key('login_password')),
        'StrongPass#2026',
      );
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();
      expect(find.text('播放本地视频'), findsOneWidget);
    },
  );

  testWidgets(
    'A02: corrupted config shows recovery warning and never offers auto-overwrite setup',
    (tester) async {
      final fake = FakeVaultService(statusState: VaultStoreStatus.corrupted);
      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.textContaining('安全配置异常'), findsOneWidget);
      expect(find.byKey(const Key('setup_submit')), findsNothing);
      expect(find.text('选择视频'), findsNothing);
    },
  );

  test('A01: background lifecycle activates privacy veil, checks monotonic grace, and screen lock ignores grace', () async {
    var now = Duration.zero;
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      displayName: '个人影院',
      password: 'StrongPass#2026',
      autoLockSeconds: 30,
      startUnlocked: true,
    );
    final container = ProviderContainer(
      overrides: [
        vaultServiceProvider.overrideWithValue(fake),
        monotonicClockProvider.overrideWithValue(() => now),
      ],
    );
    addTearDown(container.dispose);

    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    expect(container.read(authProvider).isUnlocked, isTrue);

    // Add an in-memory library item to ensure locking clears it.
    container.read(libraryProvider.notifier).add(const [
      LocalVideo('content://media/9', 'secret.mkv', 1024),
    ]);
    expect(container.read(libraryProvider), hasLength(1));

    // Going inactive immediately shows privacy veil.
    await auth.onLifecycleChanged(AppLifecycleState.inactive);
    expect(container.read(authProvider).privacyVeil, isTrue);
    await auth.onLifecycleChanged(AppLifecycleState.paused);

    // Resume within 30s grace keeps session unlocked and drops veil.
    now += const Duration(seconds: 15);
    await auth.onLifecycleChanged(AppLifecycleState.resumed);
    expect(container.read(authProvider).isUnlocked, isTrue);
    expect(container.read(authProvider).privacyVeil, isFalse);

    // Going background beyond 30s grace locks BEFORE clearing veil on resume.
    await auth.onLifecycleChanged(AppLifecycleState.paused);
    now += const Duration(seconds: 31);
    await auth.onLifecycleChanged(AppLifecycleState.resumed);
    expect(container.read(authProvider).isUnlocked, isFalse);
    expect(container.read(authProvider).phase, AuthPhase.locked);
    expect(container.read(libraryProvider), isEmpty);

    // Re-unlock and verify native screen lock ignores 30s grace immediately.
    await auth.unlock('StrongPass#2026');
    expect(container.read(authProvider).isUnlocked, isTrue);
    fake.triggerNativeScreenLock();
    await Future<void>.delayed(Duration.zero);
    expect(container.read(authProvider).isUnlocked, isFalse);
    expect(container.read(authProvider).phase, AuthPhase.locked);
  });

  test('system file picker suppresses immediate auto-lock while still veiling and honoring screen lock', () async {
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      displayName: '个人影院',
      password: 'StrongPass#2026',
      autoLockSeconds: 0,
      startUnlocked: true,
    );
    final container = ProviderContainer(
      overrides: [vaultServiceProvider.overrideWithValue(fake)],
    );
    addTearDown(container.dispose);

    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    expect(container.read(authProvider).isUnlocked, isTrue);

    final result = await auth.runWithSystemPicker(() async {
      await auth.onLifecycleChanged(AppLifecycleState.inactive);
      await auth.onLifecycleChanged(AppLifecycleState.paused);
      expect(container.read(authProvider).privacyVeil, isTrue);
      expect(container.read(authProvider).isUnlocked, isTrue);
      await auth.onLifecycleChanged(AppLifecycleState.resumed);
      return 'picked';
    });
    expect(result, 'picked');
    expect(container.read(authProvider).isUnlocked, isTrue);
    expect(container.read(authProvider).privacyVeil, isFalse);

    // System screen off during picker MUST still lock immediately.
    await auth.runWithSystemPicker(() async {
      fake.triggerNativeScreenLock();
      await Future<void>.delayed(Duration.zero);
    });
    expect(container.read(authProvider).isUnlocked, isFalse);
  });

  test('returning from the picker restores auto-lock while copying', () async {
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      startUnlocked: true,
    );
    final container = ProviderContainer(
      overrides: [vaultServiceProvider.overrideWithValue(fake)],
    );
    addTearDown(container.dispose);
    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    await auth.runWithSystemPicker(() async {
      await auth.onLifecycleChanged(AppLifecycleState.paused);
      await auth.onLifecycleChanged(AppLifecycleState.resumed);
      expect(container.read(authProvider).isUnlocked, isTrue);
      // The native call still awaits the file copy. Home is now a normal pause.
      await auth.onLifecycleChanged(AppLifecycleState.paused);
      expect(container.read(authProvider).phase, AuthPhase.locked);
    });
  });

  testWidgets('后台宽限期届满时立即锁定，返回前台会取消旧计时', (tester) async {
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      startUnlocked: true,
      autoLockSeconds: 30,
    );
    final container = ProviderContainer(
      overrides: [vaultServiceProvider.overrideWithValue(fake)],
    );
    addTearDown(container.dispose);
    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    await auth.onLifecycleChanged(AppLifecycleState.paused);
    await tester.pump(const Duration(seconds: 15));
    await auth.onLifecycleChanged(AppLifecycleState.resumed);
    await tester.pump(const Duration(seconds: 20));
    expect(container.read(authProvider).isUnlocked, isTrue);
    await auth.onLifecycleChanged(AppLifecycleState.hidden);
    await tester.pump(const Duration(seconds: 20));
    await auth.onLifecycleChanged(AppLifecycleState.paused);
    await tester.pump(const Duration(seconds: 10));
    expect(container.read(authProvider).phase, AuthPhase.locked);
    expect(container.read(authProvider).privacyVeil, isTrue);
    expect((await fake.status()).locked, isTrue);
  });

  test('只有当前会话的系统删除确认界面享受选择器宽限', () async {
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      startUnlocked: true,
    );
    final container = ProviderContainer(
      overrides: [vaultServiceProvider.overrideWithValue(fake)],
    );
    addTearDown(container.dispose);
    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    fake.onDeleteConfirmation!('session-1', true);
    await auth.onLifecycleChanged(AppLifecycleState.paused);
    expect(container.read(authProvider).isUnlocked, isTrue);
    fake.onDeleteConfirmation!('session-1', false);
    await auth.onLifecycleChanged(AppLifecycleState.resumed);
    fake.onDeleteConfirmation!('expired', true);
    await auth.onLifecycleChanged(AppLifecycleState.paused);
    expect(container.read(authProvider).isUnlocked, isFalse);
  });

  test('detaching the last view abandons a pending picker and locks', () async {
    final fake = FakeVaultService(
      statusState: VaultStoreStatus.ready,
      startUnlocked: true,
    );
    final container = ProviderContainer(
      overrides: [vaultServiceProvider.overrideWithValue(fake)],
    );
    addTearDown(container.dispose);
    final auth = container.read(authProvider.notifier);
    await auth.bootstrap();
    await auth.runWithSystemPicker(() async {
      await auth.onLifecycleChanged(AppLifecycleState.detached);
      expect(container.read(authProvider).phase, AuthPhase.locked);
    });
  });

  testWidgets(
    'Phase 1B settings: change password, update auto-lock grace, view licenses, and lock now',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '个人影院',
        password: 'OldPassword#1',
        autoLockSeconds: 0,
        startUnlocked: true,
      );
      await tester.pumpWidget(
        ProviderScope(
          overrides: [vaultServiceProvider.overrideWithValue(fake)],
          child: const VideoPrivate(),
        ),
      );
      await tester.pumpAndSettle();

      // Open Settings from LibraryPage.
      await tester.tap(find.byTooltip('安全与设置'));
      await tester.pumpAndSettle();

      expect(find.text('安全与隐私设置'), findsOneWidget);
      expect(find.textContaining('SQLCipher'), findsOneWidget);
      expect(find.textContaining('AndroidX Media3'), findsOneWidget);

      // Update auto-lock grace to 60s.
      await tester.tap(find.text('1 分钟'));
      await tester.pumpAndSettle();
      expect(fake.autoLockSeconds, 60);

      // Change password.
      await tester.tap(find.text('修改登录密码'));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('change_current_password')),
        'OldPassword#1',
      );
      await tester.enterText(
        find.byKey(const Key('change_new_password')),
        'NewPassword#2',
      );
      await tester.enterText(
        find.byKey(const Key('change_confirm_password')),
        'NewPassword#2',
      );
      await tester.tap(find.byKey(const Key('change_password_submit')));
      await tester.pumpAndSettle();
      expect(fake.password, 'NewPassword#2');

      // Lock immediately returns to login gate and requires new password.
      await tester.ensureVisible(find.text('立即锁定'));
      await tester.tap(find.text('立即锁定'));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('login_password')), findsOneWidget);

      await tester.enterText(
        find.byKey(const Key('login_password')),
        'OldPassword#1',
      );
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();
      expect(find.textContaining('密码不正确'), findsOneWidget);

      await tester.enterText(
        find.byKey(const Key('login_password')),
        'NewPassword#2',
      );
      await tester.tap(find.byKey(const Key('login_submit')));
      await tester.pumpAndSettle();
      expect(find.text('播放本地视频'), findsOneWidget);
    },
  );

  testWidgets(
    'A01: native screen lock while playing releases engine, clears library, and returns to login gate',
    (tester) async {
      final fake = FakeVaultService(
        statusState: VaultStoreStatus.ready,
        displayName: '个人影院',
        password: 'StrongPass#2026',
        autoLockSeconds: 300,
        startUnlocked: true,
      );
      final engines = <_LockTestEngine>[];
      const filesChannel = MethodChannel('vp/files');
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        filesChannel,
        (_) async => [
          {'uri': 'content://media/77', 'name': 'private_sample.mkv'},
        ],
      );

      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            vaultServiceProvider.overrideWithValue(fake),
            engineFactory.overrideWithValue((type, file, pos, play, speed) {
              final e = _LockTestEngine(type, file, pos, play, speed);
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
      expect(engines.single.released, isFalse);

      // System screen lock fires (ignores 300s grace period).
      fake.triggerNativeScreenLock();
      await tester.pumpAndSettle();

      expect(engines.single.released, isTrue);
      expect(find.byKey(const Key('login_password')), findsOneWidget);
      expect(find.text('private_sample.mkv'), findsNothing);
    },
  );
}

class _LockTestEngine extends VideoEngine {
  _LockTestEngine(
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
    publish();
  }

  @override
  Future<void> release() async {
    released = true;
  }
}
